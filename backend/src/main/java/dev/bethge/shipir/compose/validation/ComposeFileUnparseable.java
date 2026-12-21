package dev.bethge.shipir.compose.validation;

/**
 * Marks the lenient file-gate violation for a compose file Shipir cannot parse (multi-document YAML, Jackson limits,
 * broken syntax). compose-go may accept such a file and open the paths in it, so it must never reach
 * {@code docker compose config}; the caller answers 400 INVALID_COMPOSE without compose output.
 */
public final class ComposeFileUnparseable {

    private static final String MARKER = "cannot be parsed";

    private ComposeFileUnparseable() {
    }

    /** The violation line for {@code file} (a display name, never file content). */
    static String violation(String file) {
        return "compose file " + file + " " + MARKER;
    }

    public static boolean isUnparseable(String violation) {
        return violation != null && violation.endsWith(" " + MARKER);
    }
}
