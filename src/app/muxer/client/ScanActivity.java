package app.muxer.client;
import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;
import android.view.TextureView;
import android.widget.TextView;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import java.nio.ByteBuffer;
import java.util.*;

/** 真扫码：Camera2 预览 + ZXing 解码（Apache-2.0）。扫到订阅链接或节点链接后回传。 */
public class ScanActivity extends Activity {
  private TextureView preview;
  private CameraDevice camera;
  private CameraCaptureSession session;
  private ImageReader reader;
  private HandlerThread thread;
  private Handler handler;
  private volatile boolean done = false;
  private final MultiFormatReader decoder = new MultiFormatReader();

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    preview = new TextureView(this);
    setContentView(preview);
    TextView tip = new TextView(this);
    tip.setText("对准订阅或节点二维码");
    tip.setTextColor(0xFFFFFFFF); tip.setTextSize(16); tip.setPadding(48, 96, 48, 0);
    addContentView(tip, new android.view.ViewGroup.LayoutParams(-1, -2));
    Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
    hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
    hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
    decoder.setHints(hints);
    if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
      requestPermissions(new String[]{Manifest.permission.CAMERA}, 7);
    else startWhenReady();
  }
  @Override public void onRequestPermissionsResult(int req, String[] p, int[] r) {
    if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) startWhenReady();
    else { setResult(RESULT_CANCELED); finish(); }
  }
  private void startWhenReady() {
    if (preview.isAvailable()) openCamera();
    else preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
      public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture s, int w, int h) { openCamera(); }
      public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture s, int w, int h) {}
      public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture s) { return true; }
      public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture s) {}
    });
  }
  private void openCamera() {
    thread = new HandlerThread("scan"); thread.start(); handler = new Handler(thread.getLooper());
    try {
      CameraManager cm = getSystemService(CameraManager.class);
      String id = null;
      for (String cid : cm.getCameraIdList()) {
        Integer facing = cm.getCameraCharacteristics(cid).get(CameraCharacteristics.LENS_FACING);
        if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) { id = cid; break; }
      }
      if (id == null) id = cm.getCameraIdList()[0];
      reader = ImageReader.newInstance(1280, 720, ImageFormat.YUV_420_888, 2);
      reader.setOnImageAvailableListener(this::onFrame, handler);
      cm.openCamera(id, new CameraDevice.StateCallback() {
        public void onOpened(CameraDevice c) { camera = c; createSession(); }
        public void onDisconnected(CameraDevice c) { c.close(); }
        public void onError(CameraDevice c, int e) { c.close(); finish(); }
      }, handler);
    } catch (Exception e) { finish(); }
  }
  private void createSession() {
    try {
      preview.getSurfaceTexture().setDefaultBufferSize(1280, 720);
      Surface ps = new Surface(preview.getSurfaceTexture());
      List<Surface> targets = Arrays.asList(ps, reader.getSurface());
      camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
        public void onConfigured(CameraCaptureSession s) {
          session = s;
          try {
            CaptureRequest.Builder rb = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            rb.addTarget(ps); rb.addTarget(reader.getSurface());
            rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            s.setRepeatingRequest(rb.build(), null, handler);
          } catch (Exception ignored) {}
        }
        public void onConfigureFailed(CameraCaptureSession s) { finish(); }
      }, handler);
    } catch (Exception e) { finish(); }
  }
  private void onFrame(ImageReader r) {
    Image img = null;
    try {
      img = r.acquireLatestImage();
      if (img == null || done) return;
      Image.Plane plane = img.getPlanes()[0];
      ByteBuffer buf = plane.getBuffer();
      int w = img.getWidth(), h = img.getHeight(), rowStride = plane.getRowStride();
      byte[] data = new byte[rowStride * h];
      buf.get(data, 0, Math.min(data.length, buf.remaining()));
      PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, rowStride, h, 0, 0, w, h, false);
      try {
        Result res = decoder.decodeWithState(new BinaryBitmap(new HybridBinarizer(src)));
        if (res != null && res.getText() != null && !res.getText().trim().isEmpty()) {
          done = true;
          Intent out = new Intent().putExtra("scan_result", res.getText().trim());
          runOnUiThread(() -> { setResult(RESULT_OK, out); finish(); });
        }
      } catch (NotFoundException ignored) { decoder.reset(); }
    } catch (Exception ignored) {
    } finally { if (img != null) img.close(); }
  }
  @Override protected void onDestroy() {
    try { if (session != null) session.close(); } catch (Exception ignored) {}
    try { if (camera != null) camera.close(); } catch (Exception ignored) {}
    try { if (reader != null) reader.close(); } catch (Exception ignored) {}
    if (thread != null) thread.quitSafely();
    super.onDestroy();
  }
}
