/*
 * Original EVE domain utility. Uses Android PdfRenderer and bundled on-device
 * Google ML Kit text recognition (Latin and Devanagari); no network OCR.
 */
package org.telegram.ui.eve.exams;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.pdf.PdfRenderer;
import android.os.ParcelFileDescriptor;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class EvePdfOcr {
    private static final int MAX_PAGE_WINDOW = 4;
    private static final int MAX_RENDER_EDGE = 1900;
    private static final int MAX_BLOCKS_PER_PAGE = 300;
    private static final java.util.concurrent.Semaphore NATIVE_OCR_SLOT = new java.util.concurrent.Semaphore(1);

    private EvePdfOcr() {}

    public interface Cancellation { boolean isCancelled(); }
    public interface Progress { void onPage(int physicalPage); }

    public static final class Block {
        public final String text;
        public final Rect bounds;
        public final String script;

        Block(String text, Rect bounds, String script) {
            this.text = text;
            this.bounds = bounds == null ? new Rect() : new Rect(bounds);
            this.script = script;
        }
    }

    public static final class Page {
        public final int physicalPage;
        public final List<Block> blocks;

        Page(int physicalPage, List<Block> blocks) {
            this.physicalPage = physicalPage;
            this.blocks = Collections.unmodifiableList(new ArrayList<>(blocks));
        }
    }

    /** Call on a background lane. The digest is checked before reading any page.
     * OCR never establishes authenticity or updates an exam credential.
     */
    public static List<Page> read(File file, String sha256, int firstPage, int count,
                                  Cancellation cancellation, Progress progress) throws Exception {
        if (firstPage < 1 || count < 1 || count > MAX_PAGE_WINDOW ||
                file == null || !file.isFile() || file.length() > 15L * 1024 * 1024 ||
                sha256 == null || !EvePdfHelper.matchesFileSha256(file, sha256)) {
            throw new IOException("PDF identity or page window could not be verified.");
        }
        List<Page> pages = new ArrayList<>();
        ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        try (PdfRenderer renderer = new PdfRenderer(descriptor)) {
            // PdfRenderer owns and closes descriptor.
            descriptor = null;
            int end = Math.min(renderer.getPageCount(), firstPage + count - 1);
            if (firstPage > end) throw new IOException("Page is outside the PDF.");
            for (int n = firstPage; n <= end; n++) {
                checkCancelled(cancellation);
                if (progress != null) progress.onPage(n);
                List<Block> blocks = new ArrayList<>();
                // Devanagari recognizer supports both Latin and Devanagari.
                // One pass per page avoids duplicate text and a second model.
                {
                    checkCancelled(cancellation);
                    Bitmap bitmap;
                    try (PdfRenderer.Page page = renderer.openPage(n - 1)) {
                        float scale = (float) MAX_RENDER_EDGE / Math.max(page.getWidth(), page.getHeight());
                        bitmap = Bitmap.createBitmap(Math.max(1, Math.round(page.getWidth() * scale)),
                                Math.max(1, Math.round(page.getHeight() * scale)), Bitmap.Config.ARGB_8888);
                        bitmap.eraseColor(Color.WHITE);
                        try {
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        } catch (Throwable err) {
                            bitmap.recycle();
                            throw err;
                        }
                    }
                    appendRecognition(bitmap, blocks);
                }
                checkCancelled(cancellation);
                pages.add(new Page(n, blocks));
            }
        } finally {
            if (descriptor != null) descriptor.close();
        }
        return Collections.unmodifiableList(pages);
    }

    private static void appendRecognition(Bitmap bitmap, List<Block> blocks) throws Exception {
        if (!NATIVE_OCR_SLOT.tryAcquire()) {
            bitmap.recycle();
            throw new IOException("OCR is already running.");
        }
        TextRecognizer recognizer;
        try {
            recognizer = TextRecognition.getClient(new DevanagariTextRecognizerOptions.Builder().build());
        } catch (Throwable e) {
            NATIVE_OCR_SLOT.release();
            bitmap.recycle();
            throw e;
        }
        Task<Text> task = null;
        try {
            task = recognizer.process(InputImage.fromBitmap(bitmap, 0));
            Text result = Tasks.await(task, 20, TimeUnit.SECONDS);
            for (Text.TextBlock block : result.getTextBlocks()) {
                for (Text.Line line : block.getLines()) {
                    if (blocks.size() >= MAX_BLOCKS_PER_PAGE) throw new IOException("OCR block limit reached; review the page manually.");
                    if (!line.getText().trim().isEmpty()) {
                        blocks.add(new Block(line.getText(), line.getBoundingBox(), "Latin/Devanagari"));
                    }
                }
            }
        } finally {
            Runnable cleanup = () -> {
                try { recognizer.close(); } finally {
                    bitmap.recycle();
                    NATIVE_OCR_SLOT.release();
                }
            };
            if (task != null && !task.isComplete()) {
                // Native inference still owns the bitmap after a wait timeout.
                task.addOnCompleteListener(Runnable::run, ignored -> cleanup.run());
            } else cleanup.run();
        }
    }

    private static void checkCancelled(Cancellation cancellation) throws IOException {
        if (Thread.currentThread().isInterrupted() || (cancellation != null && cancellation.isCancelled())) {
            throw new IOException("OCR cancelled.");
        }
    }
}
