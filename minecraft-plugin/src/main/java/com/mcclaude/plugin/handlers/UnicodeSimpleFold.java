package com.mcclaude.plugin.handlers;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

final class UnicodeSimpleFold {
    private static final int PAGE_SIZE = 256;
    private static final int[][] PAGES = load();

    private UnicodeSimpleFold() {}

    static String fold(String text) {
        var result = new StringBuilder(text.length());
        text.codePoints().forEach(codePoint -> result.appendCodePoint(foldCodePoint(codePoint)));
        return result.toString();
    }

    private static int foldCodePoint(int codePoint) {
        // An unpaired surrogate must never match part of a supplementary character.
        if (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE) {
            return 0xFFFD;
        }
        int[] page = PAGES[codePoint / PAGE_SIZE];
        int mapped = page == null ? 0 : page[codePoint % PAGE_SIZE];
        return mapped == 0 ? codePoint : mapped;
    }

    private static int[][] load() {
        int[][] pages = new int[Character.MAX_CODE_POINT / PAGE_SIZE + 1][];
        try (var source = UnicodeSimpleFold.class.getResourceAsStream("/unicode-simple-case-fold.txt")) {
            if (source == null) {
                throw new IOException("Missing Unicode case folding data");
            }
            try (var input = new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8))) {
                String row;
                while ((row = input.readLine()) != null) {
                    if (row.isBlank() || row.startsWith("#")) {
                        continue;
                    }
                    String[] fields = row.split(" ");
                    int first = Integer.parseInt(fields[0], 16);
                    int last = Integer.parseInt(fields[1], 16);
                    int step = Integer.parseInt(fields[2], 16);
                    int target = Integer.parseInt(fields[3], 16);
                    for (int value = first; value <= last; value += step) {
                        int page = value / PAGE_SIZE;
                        if (pages[page] == null) {
                            pages[page] = new int[PAGE_SIZE];
                        }
                        pages[page][value % PAGE_SIZE] = target + value - first;
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return pages;
    }
}
