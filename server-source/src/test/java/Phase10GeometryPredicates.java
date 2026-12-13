package org.jfzr.physics.geometry;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/** Adapter for exact rational oracle testing of EPA's orientation predicate. */
public final class Phase10GeometryPredicates {
    private Phase10GeometryPredicates() {
    }

    public static void main(String[] args) throws IOException {
        var reader = new InputStreamReader(System.in, StandardCharsets.UTF_8);
        var results = new StringBuilder();
        try (BufferedReader input = new BufferedReader(reader)) {
            String line;
            while ((line = input.readLine()) != null) {
                String[] words = line.split(" ");
                int sign = Orient3.sign(vector(words, 0), vector(words, 3), vector(words, 6), vector(words, 9));
                results.append(sign).append('\n');
            }
        }
        System.out.print(results);
    }

    private static Vec3 vector(String[] words, int start) {
        return new Vec3(Double.parseDouble(words[start]),
                Double.parseDouble(words[start + 1]), Double.parseDouble(words[start + 2]));
    }
}
