package org.example;

/**
 * Written with what Java 11 lacks.
 */
public class RecentSyntaxSettings {

    private static final String BANNER = """
            two
            lines
            """;

    /**
     * Read all the same.
     */
    private final String name;

    record Pair(int left, int right) {
    }

    sealed interface Shape permits Circle {
    }

    record Circle(int radius) implements Shape {
    }
}
