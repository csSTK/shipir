package dev.bethge.shipir.compose;

import dev.bethge.shipir.compose.dto.EnvEntry;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Renders env entries to .env text and parses that text back. Parses it back, see {@link #parse}. */
public final class EnvFile {

    private static final Pattern KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,254}");
    private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9_./:@%+,-]*");

    private EnvFile() {
    }

    static String render(List<EnvEntry> entries) {
        Set<String> seen = new HashSet<>();
        StringBuilder out = new StringBuilder();
        for (EnvEntry e : entries) {
            if (e.key() == null || !KEY.matcher(e.key()).matches()) {
                throw invalid("Invalid variable name");
            }
            if (isReserved(e.key())) {
                throw reserved(List.of(e.key()));
            }
            String value = e.value() == null ? "" : e.value();
            if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\0') >= 0) {
                throw invalid("Variable values must not contain line breaks");
            }
            if (!seen.add(e.key())) {
                throw invalid("Duplicate variable name");
            }
            out.append(e.key()).append('=').append(quote(value)).append('\n');
        }
        return out.toString();
    }

    /** COMPOSE_* and DOCKER_* change how Shipir's own compose run behaves (files, project, daemon): refused for every role. */
    private static boolean isReserved(String key) {
        String upper = key.strip().toUpperCase(java.util.Locale.ROOT);
        return upper.startsWith("COMPOSE_") || upper.startsWith("DOCKER_");
    }

    private static final Pattern LEADING_JUNK = Pattern.compile("^[^A-Za-z0-9_]+");
    private static final Pattern IDENTIFIER = Pattern.compile("^[A-Za-z0-9_]+");

    /**
     * Refuses stored or file-borne .env text that defines a reserved key ({@code COMPOSE_*}, {@code DOCKER_*}, case-
     * insensitive): 400 INVALID_ENV naming the keys, never the values. {@code null} passes.
     *
     * <p>Deliberately broader than {@link #parse}: compose's own dotenv reader may accept more than we parse, and the guard
     * must never accept less than compose reads. Every line (split on CRLF, CR, LF, NEL, LS, PS, so a key after a multi-line
     * quoted value is a line of its own) loses a BOM/NEL, an {@code export} prefix and any leading quote; whatever identifier
     * is left is the key, whatever follows it ({@code =}, {@code :}, anything) is ignored. May over-block, never under-blocks.
     */
    public static void requireNoReservedKeys(String text) {
        if (text == null) {
            return;
        }
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        for (String raw : text.split("\r\n|[\r\n\u0085\u2028\u2029]")) {
            String line = raw.replaceFirst("^[\\s\uFEFF\u0085]+", "");
            if (line.startsWith("#")) {
                continue;
            }
            if (line.matches("(?s)^export[ \t].*")) {
                line = line.substring("export".length()).stripLeading();
            }
            var identifier = IDENTIFIER.matcher(LEADING_JUNK.matcher(line).replaceFirst(""));
            if (identifier.find() && isReserved(identifier.group())) {
                keys.add(identifier.group());
            }
        }
        if (!keys.isEmpty()) {
            throw reserved(List.copyOf(keys));
        }
    }

    private static DeploymentException reserved(List<String> keys) {
        return new DeploymentException(HttpStatus.BAD_REQUEST, "INVALID_ENV",
                "Variables starting with COMPOSE_ or DOCKER_ are not allowed in .env, remove: " + String.join(", ", keys),
                keys);
    }

    /**
     * Understands what {@link #render} writes plus the common forms of a hand-written or Git-supplied file: CRLF line
     * ends, an {@code export} prefix, spaces around the key, and an inline {@code # comment} after a value. Not a full
     * dotenv implementation (no multi-line values, no variable expansion).
     */
    public static List<EnvEntry> parse(String text) {
        List<EnvEntry> entries = new ArrayList<>();
        for (String raw : text.split("\r\n|\r|\n")) {
            String line = raw.strip();
            if (line.startsWith("export ") || line.startsWith("export\t")) {
                line = line.substring("export".length()).stripLeading();
            }
            int eq = line.indexOf('=');
            if (line.isBlank() || line.startsWith("#") || eq <= 0) {
                continue;
            }
            entries.add(new EnvEntry(line.substring(0, eq).strip(), unquote(stripInlineComment(line.substring(eq + 1).strip()))));
        }
        return entries;
    }

    /** Drops a trailing comment: after the closing quote of a quoted value, or from the first whitespace-then-# otherwise. */
    private static String stripInlineComment(String value) {
        if (value.startsWith("'") || value.startsWith("\"")) {
            char quote = value.charAt(0);
            for (int i = 1; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\\' && quote == '"') {
                    i++;
                } else if (c == quote) {
                    return value.substring(0, i + 1);
                }
            }
            return value;
        }
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) == '#' && Character.isWhitespace(value.charAt(i - 1))) {
                return value.substring(0, i).stripTrailing();
            }
        }
        return value.startsWith("#") ? "" : value;
    }

    private static String quote(String value) {
        if (PLAIN.matcher(value).matches()) {
            return value;
        }
        // compose reads a backslash before the closing single quote as an escape, so a trailing one needs double quotes
        if (value.indexOf('\'') < 0 && !value.endsWith("\\")) {
            return "'" + value + "'";
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\"";
    }

    private static String unquote(String raw) {
        if (raw.length() >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
            return raw.substring(1, raw.length() - 1);
        }
        if (raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            StringBuilder sb = new StringBuilder();
            String inner = raw.substring(1, raw.length() - 1);
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    c = inner.charAt(++i);
                }
                sb.append(c);
            }
            return sb.toString();
        }
        return raw;
    }

    private static DeploymentException invalid(String message) {
        return new DeploymentException(HttpStatus.BAD_REQUEST, "INVALID_ENV", message);
    }
}
