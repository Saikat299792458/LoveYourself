package com.example.loveyourself;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;
import androidx.exifinterface.media.ExifInterface;

import org.tensorflow.lite.Interpreter;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Phaser;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

public class NsfwVideoScanner {
    private static final String TAG = "NSFW_SCANNER";
    private static final float NSFW_THRESHOLD_IMAGE = 0.85f;
    private static final float NSFW_THRESHOLD_VIDEO = 0.75f;
    
    // Divide & Conquer Constants
    private static final int INITIAL_PROBES = 10;
    private static final int MAX_DEPTH = 3;
    private static final int MIN_BLOCK_SIZE_MS = 5000;
    private static final int REQUIRED_HITS = 5;

    private static final int NUM_THREADS = Math.max(1, Runtime.getRuntime().availableProcessors());

    public static class Classification {
        public final String label;
        public final float confidence;

        public Classification(String label, float confidence) {
            this.label = label;
            this.confidence = confidence;
        }
    }

    private final Context context;
    private final MappedByteBuffer modelBuffer;
    
    private final ThreadLocal<Interpreter> threadLocalInterpreter = new ThreadLocal<Interpreter>() {
        @Override
        protected Interpreter initialValue() {
            try {
                Interpreter.Options options = new Interpreter.Options();
                options.setNumThreads(1);
                return new Interpreter(modelBuffer, options);
            } catch (Exception e) {
                Log.e(TAG, "Failed to create TFLite interpreter", e);
                return null;
            }
        }
    };

    public NsfwVideoScanner(Context context) {
        this.context = context;
        MappedByteBuffer buffer;
        try {
            buffer = loadModelFile("saved_model.tflite");
        } catch (Exception e) {
            Log.e(TAG, "Failed to load TFLite model", e);
            buffer = null;
        }
        this.modelBuffer = buffer;
    }

    private MappedByteBuffer loadModelFile(String modelPath) throws Exception {
        try (android.content.res.AssetFileDescriptor fileDescriptor = context.getAssets().openFd(modelPath);
             FileInputStream inputStream = new FileInputStream(fileDescriptor.getFileDescriptor());
             FileChannel fileChannel = inputStream.getChannel()) {
            return fileChannel.map(FileChannel.MapMode.READ_ONLY, fileDescriptor.getStartOffset(), fileDescriptor.getDeclaredLength());
        }
    }

    public boolean deleteFile(Uri uri) {
        try {
            int deleted = context.getContentResolver().delete(uri, null, null);
            if (deleted > 0) return true;
        } catch (Exception e) {
            Log.e(TAG, "MediaStore delete failed: " + uri, e);
        }

        try {
            String path = getPathFromUri(uri);
            if (path != null) {
                File file = new File(path);
                return file.exists() && file.delete();
            }
        } catch (Exception e) {
            Log.e(TAG, "Direct file delete failed: " + uri, e);
        }
        return false;
    }

    private String getPathFromUri(Uri uri) {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return uri.getPath();
        }
        String[] projection = {MediaStore.MediaColumns.DATA};
        try (Cursor cursor = context.getContentResolver().query(uri, projection, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(MediaStore.MediaColumns.DATA);
                if (index != -1) return cursor.getString(index);
            }
        } catch (Exception ignored) {}
        return null;
    }

    public boolean isTakenByThisDevice(Uri uri) {
        if (isVideo(uri)) {
            String[] projection = {MediaStore.Video.Media.OWNER_PACKAGE_NAME};
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try (Cursor cursor = context.getContentResolver().query(uri, projection, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) {
                        int index = cursor.getColumnIndex(MediaStore.Video.Media.OWNER_PACKAGE_NAME);
                        if (index != -1) {
                            String owner = cursor.getString(index);
                            if (owner != null && owner.toLowerCase().contains("camera")) return true;
                        }
                    }
                } catch (Exception ignored) {}
            }

            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(context, uri);
                String location = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION);
                if (location != null) return true;
            } catch (Exception ignored) {} finally {
                try { retriever.release(); } catch (Exception ignored) {}
            }
        } else {
            try (InputStream is = context.getContentResolver().openInputStream(uri)) {
                if (is != null) {
                    ExifInterface exif = new ExifInterface(is);
                    String make = exif.getAttribute(ExifInterface.TAG_MAKE);
                    String model = exif.getAttribute(ExifInterface.TAG_MODEL);
                    if (make != null && Build.MANUFACTURER.equalsIgnoreCase(make)) return true;
                    if (model != null && Build.MODEL.equalsIgnoreCase(model)) return true;
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    private boolean isVideo(Uri uri) {
        String mimeType = context.getContentResolver().getType(uri);
        return mimeType != null && mimeType.startsWith("video/");
    }

    public Classification isNsfwVideo(Uri videoUri) {
        MediaMetadataRetriever metaRetriever = new MediaMetadataRetriever();
        try {
            metaRetriever.setDataSource(context, videoUri);
            String durationStr = metaRetriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long durationMs = durationStr != null ? Long.parseLong(durationStr) : 0;

            if (durationMs <= 0) return null;

            AtomicIntegerArray hitCount = new AtomicIntegerArray(5);
            AtomicReferenceArray<Float> maxConf = new AtomicReferenceArray<>(new Float[5]);
            for(int i=0; i<5; i++) maxConf.set(i, 0f);
            
            AtomicBoolean nsfwFound = new AtomicBoolean(false);
            ExecutorService executor = Executors.newFixedThreadPool(NUM_THREADS);
            Phaser phaser = new Phaser(1); // 1 for the main thread
            
            Log.d(TAG, "Starting Divide & Conquer scan for video: " + videoUri);

            // Initial Probes
            long segmentSize = durationMs / (INITIAL_PROBES + 1);
            for (int i = 1; i <= INITIAL_PROBES; i++) {
                long probeTime = i * segmentSize;
                long start = (i - 1) * segmentSize;
                long end = (i == INITIAL_PROBES) ? durationMs : (i + 1) * segmentSize;
                submitScanTask(executor, phaser, videoUri, probeTime, start, end, 0, nsfwFound, hitCount, maxConf);
            }

            // Wait for all recursive branches to finish
            phaser.arriveAndAwaitAdvance();
            executor.shutdown();
            executor.awaitTermination(5, TimeUnit.SECONDS);

            int bestIndex = -1;
            int maxHits = 0;
            for (int i : new int[]{1, 3, 4}) {
                int hits = hitCount.get(i);
                if (hits >= REQUIRED_HITS || (hits >= 3 && hits > maxHits)) {
                    maxHits = hits;
                    bestIndex = i;
                }
            }

            if (bestIndex != -1) {
                String[] labels = {"Drawings", "Hentai", "Neutral", "Porn", "Sexy"};
                return new Classification(labels[bestIndex], maxConf.get(bestIndex));
            }
        } catch (Exception e) {
            Log.e(TAG, "Error in Divide & Conquer scan", e);
        } finally {
            try { metaRetriever.release(); } catch (Exception ignored) {}
        }
        return null;
    }

    private void submitScanTask(ExecutorService executor, Phaser phaser, Uri uri, long timeMs, long startMs, long endMs, int depth, 
                               AtomicBoolean found, AtomicIntegerArray hitCount, AtomicReferenceArray<Float> maxConf) {
        if (found.get() || depth > MAX_DEPTH) return;

        phaser.register();
        executor.execute(() -> {
            try {
                if (found.get()) return;

                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    retriever.setDataSource(context, uri);
                    Bitmap frame = retriever.getFrameAtTime(timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    if (frame != null) {
                        Classification classification = isNsfw(frame, NSFW_THRESHOLD_VIDEO);
                        frame.recycle();
                        
                        if (classification != null) {
                            int index = getLabelIndex(classification.label);
                            if (index != -1) {
                                hitCount.incrementAndGet(index);
                                synchronized (maxConf) {
                                    if (classification.confidence > maxConf.get(index)) maxConf.set(index, classification.confidence);
                                }
                                if (hitCount.get(index) >= REQUIRED_HITS) {
                                    found.set(true);
                                    return;
                                }
                            }
                            
                            // Suspect segment! Divide and zoom in.
                            if (depth < MAX_DEPTH && (endMs - startMs) > MIN_BLOCK_SIZE_MS) {
                                Log.d(TAG, "Zooming in at " + timeMs + "ms (Depth: " + (depth + 1) + ")");
                                long midLeft = startMs + (timeMs - startMs) / 2;
                                long midRight = timeMs + (endMs - timeMs) / 2;
                                
                                submitScanTask(executor, phaser, uri, midLeft, startMs, timeMs, depth + 1, found, hitCount, maxConf);
                                submitScanTask(executor, phaser, uri, midRight, timeMs, endMs, depth + 1, found, hitCount, maxConf);
                            }
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Recursive task failed", e);
                } finally {
                    try { retriever.release(); } catch (Exception ignored) {}
                }
            } finally {
                phaser.arriveAndDeregister();
            }
        });
    }

    private int getLabelIndex(String label) {
        switch (label) {
            case "Drawings": return 0;
            case "Hentai": return 1;
            case "Neutral": return 2;
            case "Porn": return 3;
            case "Sexy": return 4;
            default: return -1;
        }
    }

    public Classification isNsfwImage(Uri imageUri) {
        try (InputStream is = context.getContentResolver().openInputStream(imageUri)) {
            Bitmap bitmap = BitmapFactory.decodeStream(is);
            if (bitmap != null) {
                Classification result = isNsfw(bitmap, NSFW_THRESHOLD_IMAGE);
                bitmap.recycle();
                return result;
            }
        } catch (Exception e) {
            Log.e(TAG, "Error analyzing image " + imageUri, e);
        }
        return null;
    }

    private Classification isNsfw(Bitmap bitmap, float threshold) {
        Interpreter interpreter = threadLocalInterpreter.get();
        if (interpreter == null) return null;

        Bitmap resizedBitmap = Bitmap.createScaledBitmap(bitmap, 224, 224, true);
        ByteBuffer byteBuffer = convertBitmapToByteBuffer(resizedBitmap);

        float[][] output = new float[1][5];
        interpreter.run(byteBuffer, output);

        resizedBitmap.recycle();

        String[] labels = {"Drawings", "Hentai", "Neutral", "Porn", "Sexy"};
        int maxIndex = -1;
        float maxProb = -1f;
        for (int i = 0; i < 5; i++) {
            if (output[0][i] > maxProb) {
                maxProb = output[0][i];
                maxIndex = i;
            }
        }

        if (maxIndex == 0 || maxIndex == 2) return null;

        if (maxProb >= threshold) {
            Log.w(TAG, "NSFW DETECTED: " + labels[maxIndex] + " with confidence " + maxProb);
            return new Classification(labels[maxIndex], maxProb);
        }
        return null;
    }

    private ByteBuffer convertBitmapToByteBuffer(Bitmap bitmap) {
        ByteBuffer byteBuffer = ByteBuffer.allocateDirect(4 * 224 * 224 * 3);
        byteBuffer.order(ByteOrder.nativeOrder());
        int[] intValues = new int[224 * 224];
        bitmap.getPixels(intValues, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
        int pixel = 0;
        for (int i = 0; i < 224; ++i) {
            for (int j = 0; j < 224; ++j) {
                final int val = intValues[pixel++];
                byteBuffer.putFloat(((val >> 16) & 0xFF) / 255.0f);
                byteBuffer.putFloat(((val >> 8) & 0xFF) / 255.0f);
                byteBuffer.putFloat((val & 0xFF) / 255.0f);
            }
        }
        return byteBuffer;
    }
}
