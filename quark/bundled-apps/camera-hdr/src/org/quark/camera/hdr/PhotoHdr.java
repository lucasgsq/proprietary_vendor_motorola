package org.quark.camera.hdr;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.view.Surface;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class PhotoHdr {
    private static final String TAG = "QuarkHdr";
    private static final Object LOCK = new Object();
    private static final Map<Surface, WeakReference<ImageReader>> READERS = new WeakHashMap<>();
    private static volatile WeakReference<Activity> host = new WeakReference<>(null);
    private static Session live;
    private static Shot running;

    private PhotoHdr() {}

    public static boolean supports(String id) {
        return "0".equals(id) && ("quark".equals(Build.DEVICE) || "quark_umts".equals(Build.DEVICE));
    }

    public static int[] modes(String id, int[] nativeModes) {
        return supports(id) ? new int[]{0, 1} : nativeModes;
    }

    public static List<Integer> selector(String key, String id) {
        if (!"com.motorola.camera.hdr".equals(key) || !supports(id)) return null;
        try {
            Class<?> helper = Class.forName("com.motorola.camera.settings.SettingsHelper");
            if (Boolean.TRUE.equals(helper.getMethod("isPhotoMode").invoke(null))) {
                return new ArrayList<>(Arrays.asList(0, 1));
            }
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return null;
        }
        return null;
    }

    public static void previewBuffer(SurfaceTexture texture, int width, int height) {
        if (width == 1440 && height == 1080) {
            try {
                Class<?> settings = Class.forName("com.motorola.camera.settings.SettingsManager");
                String id = (String) settings.getMethod("getCurrentCameraId").invoke(null);
                if (selector("com.motorola.camera.hdr", id) != null) width = 1920;
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // Keep the stock stream when configuring any other mode.
            }
        }
        texture.setDefaultBufferSize(width, height);
    }

    public static void attach(Activity activity) {
        host = new WeakReference<>(activity);
    }

    public static void detach(Activity activity) {
        if (host.get() != activity) return;
        host.clear();
        synchronized (LOCK) {
            if (running != null) running.cancel();
        }
    }

    public static void reader(ImageReader reader, Surface surface) {
        if (reader.getImageFormat() != ImageFormat.JPEG) return;
        synchronized (LOCK) {
            READERS.put(surface, new WeakReference<>(reader));
        }
    }

    public static void configured(CameraCaptureSession camera, List<?> outputs) {
        if (!supports(camera.getDevice().getId())) return;
        synchronized (LOCK) {
            if (running != null) running.cancel();
            live = null;
            for (Object output : outputs) {
                Surface surface = output instanceof OutputConfiguration
                        ? ((OutputConfiguration) output).getSurface()
                        : output instanceof Surface ? (Surface) output : null;
                WeakReference<ImageReader> reference = READERS.get(surface);
                ImageReader jpeg = reference == null ? null : reference.get();
                if (jpeg != null) {
                    live = new Session(camera, jpeg, surface);
                    break;
                }
            }
        }
    }

    public static void closed(CameraCaptureSession camera) {
        synchronized (LOCK) {
            if (live != null && live.camera == camera) {
                if (running != null && running.session == live) running.cancel();
                live = null;
            }
        }
    }

    public static int repeating(CameraCaptureSession camera, CaptureRequest request,
            CameraCaptureSession.CaptureCallback callback, Handler handler) throws CameraAccessException {
        synchronized (LOCK) {
            if (live == null || live.camera != camera) {
                return camera.setRepeatingRequest(request, callback, handler);
            }
            live.request = request;
            live.callback = callback;
            live.handler = handler;
            if (running != null && running.session == live && !running.previewRestored) {
                return live.sequence;
            }
            live.sequence = camera.setRepeatingRequest(request, callback, handler);
            return live.sequence;
        }
    }

    private static boolean selected() {
        try {
            Class<?> settings = Class.forName("com.motorola.camera.settings.SettingsManager");
            Class<?> helper = Class.forName("com.motorola.camera.settings.SettingsHelper");
            if (!Boolean.TRUE.equals(helper.getMethod("isPhotoMode").invoke(null))) return false;
            if (!supports((String) settings.getMethod("getCurrentCameraId").invoke(null))) return false;
            Field keyField = settings.getField("HDR");
            Object setting = settings.getMethod("get", keyField.getType()).invoke(null, keyField.get(null));
            return Integer.valueOf(1).equals(setting.getClass().getField("mValue").get(setting));
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return false;
        }
    }

    public static boolean shutter(Enum<?> event) {
        if (event == null || !"SHUTTER_BUTTON_CLICKED".equals(event.name())) return false;
        Activity activity = host.get();
        if (activity == null || !activity.hasWindowFocus()) return false;
        String action = activity.getIntent().getAction();
        if (MediaStore.ACTION_IMAGE_CAPTURE.equals(action)
                || MediaStore.ACTION_IMAGE_CAPTURE_SECURE.equals(action) || !selected()) return false;
        synchronized (LOCK) {
            if (running != null) return true;
            if (live == null || live.request == null || !live.jpegSurface.isValid()) {
                toast(activity, "Aguarde a prévia da câmera para capturar o HDR.");
                return true;
            }
            int rotation = activity.getWindowManager().getDefaultDisplay().getRotation();
            running = new Shot(activity.getApplicationContext(), live, live.request, rotation);
            running.worker.start();
        }
        return true;
    }

    public static boolean image(ImageReader reader) {
        Shot shot;
        CompletableFuture<byte[]> frame;
        synchronized (LOCK) {
            shot = running;
            if (shot == null || shot.session.jpeg != reader || shot.previewRestored) return false;
            frame = shot.jpeg;
        }
        try (Image image = reader.acquireNextImage()) {
            if (image != null && frame != null && !frame.isDone()) {
                ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                byte[] data = new byte[buffer.remaining()];
                buffer.get(data);
                frame.complete(data);
            }
        } catch (RuntimeException error) {
            if (frame != null) frame.completeExceptionally(error);
        }
        return true;
    }

    private static void toast(Context context, String value) {
        new Handler(context.getMainLooper()).post(() ->
                Toast.makeText(context, value, Toast.LENGTH_SHORT).show());
    }

    private static final class Session {
        final CameraCaptureSession camera;
        final ImageReader jpeg;
        final Surface jpegSurface;
        CaptureRequest request;
        CameraCaptureSession.CaptureCallback callback;
        Handler handler;
        int sequence;

        Session(CameraCaptureSession camera, ImageReader jpeg, Surface surface) {
            this.camera = camera;
            this.jpeg = jpeg;
            jpegSurface = surface;
        }
    }

    private static final class Shot {
        final Context context;
        final Session session;
        final CaptureRequest preview;
        final int rotation;
        final Thread worker;
        volatile CompletableFuture<byte[]> jpeg;
        boolean previewRestored;

        Shot(Context context, Session session, CaptureRequest preview, int rotation) {
            this.context = context;
            this.session = session;
            this.preview = preview;
            this.rotation = rotation;
            worker = new Thread(this::run, "Quark HDR");
        }

        void cancel() {
            worker.interrupt();
        }

        private void restore() {
            synchronized (LOCK) {
                if (previewRestored) return;
                previewRestored = true;
                if (live != session || session.request == null) return;
                try {
                    session.sequence = session.camera.setRepeatingRequest(session.request,
                            session.callback, session.handler);
                } catch (CameraAccessException | IllegalStateException ignored) {
                    // The camera was closed or switched by the original activity.
                }
            }
        }

        private void run() {
            HandlerThread callbacks = new HandlerThread("Quark HDR capture");
            callbacks.start();
            try {
                Handler handler = new Handler(callbacks.getLooper());
                CameraManager manager = context.getSystemService(CameraManager.class);
                CameraDevice device = session.camera.getDevice();
                CameraCharacteristics caps = manager.getCameraCharacteristics(device.getId());
                Range<Integer> range = caps.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                Rational step = caps.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
                Integer orientation = caps.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if (range == null || range.getLower() >= 0 || range.getUpper() <= 0
                        || step == null || step.floatValue() <= 0 || orientation == null) {
                    throw new IOException("Compensação de exposição indisponível.");
                }
                int span = Math.max(1, Math.round(2f / step.floatValue()));
                int[] levels = {Math.max(-span, range.getLower()), 0, Math.min(span, range.getUpper())};
                Method getTargets = CaptureRequest.class.getMethod("getTargets");
                Collection<?> targets = (Collection<?>) getTargets.invoke(preview);
                CameraDevice activeDevice = session.camera.getDevice();
                CaptureRequest.Builder repeating = activeDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                for (Object target : targets) {
                    if (target instanceof Surface && target != session.jpegSurface) {
                        repeating.addTarget((Surface) target);
                    }
                }
                copy(preview, repeating, CaptureRequest.SCALER_CROP_REGION);
                copy(preview, repeating, CaptureRequest.CONTROL_AF_MODE);
                repeating.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                repeating.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
                toast(context, "HDR: mantenha o aparelho firme.");
                Log.i(TAG, "original shutter: using current Photo session");
                byte[][] images = new byte[3][];
                Log.i(TAG, "AE convergence HDR diagnostic");
                for (int i : new int[] {1, 0, 2}) {
                    images[i] = capture(device, repeating, handler, levels[i]);
                }
                restore();
                boolean fused = save(context, images, (orientation - 90 * rotation + 360) % 360);
                toast(context, fused ? "Foto HDR salva." : "Foto salva sem fusão HDR.");
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (Exception error) {
                Log.w(TAG, "capture_error " + error.getClass().getSimpleName() + " " + error.getMessage());
                toast(context, "Foto HDR não salva. Tente novamente.");
            } finally {
                restore();
                callbacks.quitSafely();
                synchronized (LOCK) {
                    if (running == this) running = null;
                }
            }
        }

        private byte[] capture(CameraDevice device, CaptureRequest.Builder repeat, Handler handler,
                int level) throws Exception {
            CompletableFuture<Void> ready = new CompletableFuture<>();
            CompletableFuture<Void> drained = new CompletableFuture<>();
            repeat.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, level);
            session.camera.setRepeatingRequest(repeat.build(), new CameraCaptureSession.CaptureCallback() {
                int count;
                int stable;
                final long started = android.os.SystemClock.elapsedRealtime();
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r,
                        TotalCaptureResult result) {
                    ++count;
                    Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
                    stable = ae != null && (ae == CaptureResult.CONTROL_AE_STATE_CONVERGED
                            || ae == CaptureResult.CONTROL_AE_STATE_LOCKED) ? stable + 1 : 0;
                    if (stable >= 8 && android.os.SystemClock.elapsedRealtime() - started >= 1500
                            && ready.complete(null)) {
                        Log.i(TAG, "bracket_ready level=" + level + " frames=" + count + " ae=" + ae);
                    }
                }
                @Override public void onCaptureSequenceCompleted(CameraCaptureSession s,
                        int sequenceId, long lastFrameNumber) {
                    drained.complete(null);
                }
                @Override public void onCaptureSequenceAborted(CameraCaptureSession s,
                        int sequenceId) {
                    drained.completeExceptionally(new IOException("Prévia interrompida durante HDR."));
                }
            }, handler);
            ready.get(12, TimeUnit.SECONDS);
            session.camera.stopRepeating();
            drained.get(12, TimeUnit.SECONDS);
            Log.i(TAG, "preview drained before bracket level=" + level);
            CaptureRequest.Builder still = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            still.addTarget(session.jpegSurface);
            copy(preview, still, CaptureRequest.SCALER_CROP_REGION);
            still.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            still.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, level);
            still.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
            still.set(CaptureRequest.JPEG_ORIENTATION, 0);
            CompletableFuture<byte[]> encoded = new CompletableFuture<>();
            jpeg = encoded;
            CompletableFuture<Void> completed = new CompletableFuture<>();
            session.camera.capture(still.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r,
                        TotalCaptureResult result) {
                    Log.i(TAG, "bracket_metadata level=" + level
                            + " ae=" + result.get(CaptureResult.CONTROL_AE_STATE)
                            + " ev=" + result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION)
                            + " time_ns=" + result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                            + " iso=" + result.get(CaptureResult.SENSOR_SENSITIVITY));
                    completed.complete(null);
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest r,
                        CaptureFailure failure) {
                    completed.completeExceptionally(new IOException("Falha na exposição."));
                }
            }, handler);
            completed.get(12, TimeUnit.SECONDS);
            return encoded.get(12, TimeUnit.SECONDS);
        }
    }

    private static <T> void copy(CaptureRequest source, CaptureRequest.Builder output,
            CaptureRequest.Key<T> key) {
        T value = source.get(key);
        if (value != null) output.set(key, value);
    }

    private static boolean save(Context context, byte[][] photos, int degrees) throws IOException {
        File temp = File.createTempFile("hdr-", ".jpg", context.getCacheDir());
        Uri item = null;
        boolean committed = false;
        boolean fused = true;
        try {
            try (OutputStream stream = new FileOutputStream(temp)) {
                ExposureFusion.write(photos, stream);
            } catch (ExposureFusion.BracketRejected rejected) {
                Log.w(TAG, "HDR rejected: " + rejected.getMessage());
                Files.write(temp.toPath(), photos[1]);
                fused = false;
            }
            if (Thread.currentThread().isInterrupted()) throw new IOException("Captura cancelada.");
            ExifInterface exif = new ExifInterface(temp.toString());
            int orientation = degrees == 90 ? ExifInterface.ORIENTATION_ROTATE_90
                    : degrees == 180 ? ExifInterface.ORIENTATION_ROTATE_180
                    : degrees == 270 ? ExifInterface.ORIENTATION_ROTATE_270
                    : ExifInterface.ORIENTATION_NORMAL;
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, Integer.toString(orientation));
            exif.saveAttributes();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, (fused ? "IMG_HDR_" : "IMG_") + System.currentTimeMillis() + ".jpg");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            item = context.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (item == null) throw new IOException("Galeria indisponível.");
            try (OutputStream stream = context.getContentResolver().openOutputStream(item)) {
                if (stream == null) throw new IOException("Falha ao abrir o arquivo.");
                Files.copy(temp.toPath(), stream);
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (context.getContentResolver().update(item, values, null, null) != 1) {
                throw new IOException("Falha ao publicar a foto.");
            }
            committed = true;
            Log.i(TAG, fused ? "jpeg saved" : "neutral jpeg saved");
            return fused;
        } finally {
            if (!committed && item != null) context.getContentResolver().delete(item, null, null);
            temp.delete();
        }
    }
}
