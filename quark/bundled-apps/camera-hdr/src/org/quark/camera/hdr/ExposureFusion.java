package org.quark.camera.hdr;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;

final class ExposureFusion {
    static final class BracketRejected extends IOException {
        BracketRejected(String reason) {
            super(reason);
        }
    }

    private static final int STRIPE = 96;
    private static final int GRID = 24;
    private static final int SAMPLE = 16;

    private static int y(int rgb) {
        return (54 * ((rgb >>> 16) & 255) + 183 * ((rgb >>> 8) & 255) + 19 * (rgb & 255)) >> 8;
    }

    private static float edge(int[] image, int width, int x, int row) {
        int i = row * width + x;
        return Math.abs(y(image[i + 1]) - y(image[i - 1]))
                + Math.abs(y(image[i + width]) - y(image[i - width]));
    }

    private static int[] align(int[] ref, int[] other, int w, int h) throws IOException {
        double best = -1.0;
        int bestX = 0;
        int bestY = 0;
        for (int dy = -6; dy <= 6; dy++) {
            for (int dx = -6; dx <= 6; dx++) {
                double xy = 0, xx = 0, yy = 0;
                for (int row = 12; row < h - 12; row += 3) {
                    for (int x = 12; x < w - 12; x += 3) {
                        float a = edge(ref, w, x, row);
                        float b = edge(other, w, x + dx, row + dy);
                        xy += a * b;
                        xx += a * a;
                        yy += b * b;
                    }
                }
                double score = (xy + 1) / (Math.sqrt(xx * yy) + 1)
                        - 0.003 * (Math.abs(dx) + Math.abs(dy));
                if (score > best) {
                    best = score;
                    bestX = dx;
                    bestY = dy;
                }
            }
        }
        if (best < 0.36 || Math.abs(bestX) == 6 || Math.abs(bestY) == 6) {
            throw new BracketRejected("Mantenha o Quark parado durante as três fotos.");
        }
        return new int[]{bestX, bestY};
    }

    private static float wellExposed(int rgb, int contrast) {
        // Favor information away from clipping and retain local detail.
        float luma = y(rgb) / 255f;
        float distance = luma - 0.5f;
        return (float) Math.exp(-12f * distance * distance) * (1f + Math.min(contrast, 42) / 26f);
    }

    private static int clamp(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private static float blend(float[] map, int x, int row, float fx, float fy) {
        int p = row * GRID + x;
        float upper = map[p] * (1 - fx) + map[p + 1] * fx;
        float lower = map[p + GRID] * (1 - fx) + map[p + GRID + 1] * fx;
        return upper * (1 - fy) + lower * fy;
    }

    static void write(byte[][] jpegs, OutputStream destination) throws IOException {
        BitmapRegionDecoder[] decoders = new BitmapRegionDecoder[3];
        Bitmap result = null;
        try {
            int[][] thumbnails = new int[3][];
            BitmapFactory.Options thumbnailOptions = new BitmapFactory.Options();
            thumbnailOptions.inSampleSize = SAMPLE;
            int w = 0, h = 0;
            double[] luma = new double[3];
            for (int i = 0; i < 3; i++) {
                decoders[i] = BitmapRegionDecoder.newInstance(jpegs[i], 0, jpegs[i].length, false);
                Bitmap thumb = BitmapFactory.decodeByteArray(jpegs[i], 0, jpegs[i].length,
                        thumbnailOptions);
                if (decoders[i] == null || thumb == null) throw new IOException("JPEG inválido.");
                try {
                    w = thumb.getWidth();
                    h = thumb.getHeight();
                    thumbnails[i] = new int[w * h];
                    thumb.getPixels(thumbnails[i], 0, w, 0, 0, w, h);
                    for (int pixel : thumbnails[i]) luma[i] += y(pixel);
                    luma[i] /= thumbnails[i].length;
                } finally {
                    thumb.recycle();
                }
            }
            int width = decoders[1].getWidth(), height = decoders[1].getHeight();
            for (BitmapRegionDecoder decoder : decoders) {
                if (decoder.getWidth() != width || decoder.getHeight() != height) {
                    throw new IOException("As fotos têm dimensões diferentes.");
                }
            }
            if (luma[1] - luma[0] < 5 || luma[2] - luma[1] < 5) {
                Log.w("QuarkHdr", "bracket luma=" + Math.round(luma[0]) + "/"
                        + Math.round(luma[1]) + "/" + Math.round(luma[2]));
                throw new BracketRejected("A cena não produziu três exposições distintas.");
            }
            int[][] offsets = {align(thumbnails[1], thumbnails[0], w, h), {0, 0},
                    align(thumbnails[1], thumbnails[2], w, h)};

            float[][] weights = new float[3][GRID * GRID];
            for (int gy = 0; gy < GRID; gy++) {
                for (int gx = 0; gx < GRID; gx++) {
                    int cell = gy * GRID + gx;
                    for (int i = 0; i < 3; i++) {
                        float sum = 0;
                        for (int cy = -2; cy <= 2; cy++) {
                            for (int cx = -2; cx <= 2; cx++) {
                                int px = clamp(gx * (w - 1) / (GRID - 1) + cx + offsets[i][0], 1, w - 2);
                                int py = clamp(gy * (h - 1) / (GRID - 1) + cy + offsets[i][1], 1, h - 2);
                                sum += wellExposed(thumbnails[i][py * w + px],
                                        (int) edge(thumbnails[i], w, px, py));
                            }
                        }
                        weights[i][cell] = sum / 25f;
                    }
                }
            }

            int[] dx = new int[3], dy = new int[3];
            for (int i = 0; i < 3; i++) {
                dx[i] = offsets[i][0] * SAMPLE;
                dy[i] = offsets[i][1] * SAMPLE;
            }
            int left = Math.max(0, Math.max(-dx[0], -dx[2]));
            int right = Math.min(width, Math.min(width - dx[0], width - dx[2]));
            int top = Math.max(0, Math.max(-dy[0], -dy[2]));
            int bottom = Math.min(height, Math.min(height - dy[0], height - dy[2]));
            int outW = right - left, outH = bottom - top;
            result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            result.setHasAlpha(false);
            int[][] stripes = new int[3][outW * STRIPE];
            int[] pixels = new int[outW * STRIPE];
            double[] contributions = new double[3];
            double difference = 0;
            for (int line = 0; line < outH; line += STRIPE) {
                int rows = Math.min(STRIPE, outH - line);
                for (int i = 0; i < 3; i++) {
                    Rect region = new Rect(left + dx[i], top + line + dy[i], right + dx[i],
                            top + line + rows + dy[i]);
                    Bitmap stripe = decoders[i].decodeRegion(region, null);
                    if (stripe == null) throw new IOException("Falha ao decodificar faixa do JPEG.");
                    try {
                        stripe.getPixels(stripes[i], 0, outW, 0, 0, outW, rows);
                    } finally {
                        stripe.recycle();
                    }
                }
                for (int row = 0; row < rows; row++) {
                    float gy = (top + line + row) * (GRID - 1f) / height;
                    int cellY = Math.min(GRID - 2, (int) gy);
                    for (int x = 0; x < outW; x++) {
                        float gx = (left + x) * (GRID - 1f) / width;
                        int cellX = Math.min(GRID - 2, (int) gx);
                        int k = row * outW + x;
                        int a = stripes[0][k], b = stripes[1][k], c = stripes[2][k];
                        float wa = blend(weights[0], cellX, cellY, gx - cellX, gy - cellY);
                        float wb = blend(weights[1], cellX, cellY, gx - cellX, gy - cellY);
                        float wc = blend(weights[2], cellX, cellY, gx - cellX, gy - cellY);
                        // Local motion can reverse the measured exposure order.
                        if (y(a) > y(b) + 16 || y(c) + 16 < y(b)) {
                            wa *= 0.08f;
                            wc *= 0.08f;
                        }
                        float total = wa + wb + wc;
                        wa /= total;
                        wb /= total;
                        wc /= total;
                        contributions[0] += wa;
                        contributions[1] += wb;
                        contributions[2] += wc;
                        int red = Math.round(wa * ((a >>> 16) & 255) + wb * ((b >>> 16) & 255)
                                + wc * ((c >>> 16) & 255));
                        int green = Math.round(wa * ((a >>> 8) & 255) + wb * ((b >>> 8) & 255)
                                + wc * ((c >>> 8) & 255));
                        int blue = Math.round(wa * (a & 255) + wb * (b & 255) + wc * (c & 255));
                        pixels[k] = 0xff000000 | red << 16 | green << 8 | blue;
                        difference += Math.abs(y(pixels[k]) - y(b));
                    }
                }
                result.setPixels(pixels, 0, outW, 0, line, outW, rows);
            }
            double count = (double) outW * outH;
            for (double weight : contributions) {
                if (weight / count < 0.04) throw new IOException("A fusão descartou uma exposição.");
            }
            if (difference / count < 0.8) throw new IOException("A fusão não alterou a imagem-base.");
            if (!result.compress(Bitmap.CompressFormat.JPEG, 95, destination)) {
                throw new IOException("Falha ao gerar o JPEG.");
            }
            Log.i("QuarkHdr", "fusion inputs=3 width=" + outW + " height=" + outH
                    + " luma=" + Math.round(luma[0]) + "/" + Math.round(luma[1]) + "/" + Math.round(luma[2])
                    + " weights=" + Math.round(100 * contributions[0] / count) + "/"
                    + Math.round(100 * contributions[1] / count) + "/"
                    + Math.round(100 * contributions[2] / count)
                    + " mean_delta=" + Math.round(100 * difference / count) / 100.0);
        } finally {
            if (result != null) result.recycle();
            for (BitmapRegionDecoder decoder : decoders) if (decoder != null) decoder.recycle();
        }
    }
}
