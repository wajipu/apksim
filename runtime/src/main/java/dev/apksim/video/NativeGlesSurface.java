package dev.apksim.video;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/** Connects an Android native window to the SurfaceView or TextureView displaying it. */
final class NativeGlesSurface {
  private NativeGlesSurface() {}
  private static final AtomicBoolean first = new AtomicBoolean();

  static int[] size(Surface surface) {
    SurfaceTexture texture = VideoSurfaces.textureOf(surface);
    int[] size = VideoSurfaces.bufferSize(texture);
    return size != null ? size : VideoSurfaces.viewSize(texture);
  }

  static void present(Surface surface, ByteBuffer bgra, int width, int height) {
    SurfaceTexture texture = VideoSurfaces.textureOf(surface);
    if (texture == null) return;
    Bitmap picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    picture.copyPixelsFromBuffer(bgra);
    VideoSurfaces.publish(texture, picture);
    if (first.compareAndSet(false, true)) {
      System.err.println("[apksim] native GLES first surface frame " + width + "x" + height);
    }
  }
}
