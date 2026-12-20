package com.gying.movie.service.impl;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.function.Consumer;

/** Reads a pinned file prefix with a bounded buffer, including newest appended lines first. */
final class TransferFailureReviewReader {
    static final int MAX_LINE_BYTES = 65_536;
    private TransferFailureReviewReader() { }

    static void read(Path path, long length, boolean reverse, Consumer<String> lines) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(path.toFile(), "r")) {
            long budget = Math.min(length, input.length());
            byte[] block = new byte[8192];
            ByteArrayOutputStream line = new ByteArrayOutputStream(2048);
            boolean oversized = false;
            if (reverse) {
                long position = budget;
                while (position > 0) {
                    int size = (int) Math.min(block.length, position);
                    position -= size;
                    input.seek(position);
                    input.readFully(block, 0, size);
                    for (int index = size - 1; index >= 0; index--) {
                        if (block[index] == '\n') {
                            emit(line, oversized, true, lines);
                            line.reset(); oversized = false;
                        } else if (line.size() < MAX_LINE_BYTES) {
                            line.write(block[index]);
                        } else { oversized = true; }
                    }
                }
                emit(line, oversized, true, lines);
            } else {
                long position = 0;
                while (position < budget) {
                    int size = (int) Math.min(block.length, budget - position);
                    input.readFully(block, 0, size);
                    position += size;
                    for (int index = 0; index < size; index++) {
                        if (block[index] == '\n') {
                            emit(line, oversized, false, lines);
                            line.reset(); oversized = false;
                        } else if (line.size() < MAX_LINE_BYTES) {
                            line.write(block[index]);
                        } else { oversized = true; }
                    }
                }
                emit(line, oversized, false, lines);
            }
        }
    }

    private static void emit(ByteArrayOutputStream output, boolean oversized, boolean reverse, Consumer<String> lines) {
        if (oversized) { lines.accept(null); return; }
        if (output.size() == 0) return;
        byte[] bytes = output.toByteArray();
        if (reverse) {
            for (int left = 0, right = bytes.length - 1; left < right; left++, right--) {
                byte temporary = bytes[left]; bytes[left] = bytes[right]; bytes[right] = temporary;
            }
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!text.isBlank()) lines.accept(text);
    }
}
