package dev.bethge.shipir.compose.validation;

import java.nio.file.Path;
import java.util.List;

/**
 * One finding of the raw compose file policy, typed so callers decide on the kind and never on the message text.
 *
 * @param kind    what the finding is about
 * @param message the text shown to the user (never file content)
 */
public record ComposeFileViolation(Kind kind, String message) {

    public enum Kind {
        /** A {@code provider:} service: compose starts its executable on the Shipir host, even for {@code down}. */
        PROVIDER(true),
        /** An alias, merge key or YAML tag where the policy cannot see what compose resolves. */
        ALIAS(true),
        /** The alias check itself failed, so nothing is known. */
        ALIAS_UNCHECKED(true),
        /** Compose file Shipir cannot parse (compose may still accept it). */
        UNPARSEABLE(true),
        /** Compose file Shipir may not or cannot read (size cap, link, unreadable). */
        UNANALYSED(true),
        /** Include nesting deeper than the policy follows: what is beyond is unchecked. */
        NESTING_TOO_DEEP(true),
        /** More references or findings than the policy processes: the rest is unchecked. */
        TOO_LARGE_TO_CHECK(true),
        /** The entry compose file itself is outside the deployment directory. */
        ENTRY_OUTSIDE(true),
        /** Remote ({@code oci://}, git, https) include/extends source: compose fetches and loads it. */
        REMOTE_SOURCE(true),
        /** An include/extends/project_directory reference that is outside, variable, invalid or uncovered: compose loads it as compose file. */
        SOURCE_REFERENCE(true),
        /** An env_file, label_file, secrets or configs file reference that breaks the path rules: compose reads data from it, never runs or loads it. */
        DATA_FILE_REFERENCE(false),
        /** The deployment directory cannot be resolved. */
        DIRECTORY_UNRESOLVED(true);

        private final boolean makesComposeExecuteOrLoad;

        Kind(boolean makesComposeExecuteOrLoad) {
            this.makesComposeExecuteOrLoad = makesComposeExecuteOrLoad;
        }

        /**
         * Whether a finding of this kind can make compose execute something or load further compose content on the Shipir host
         * (or hides what it would). Everything is true except {@link #DATA_FILE_REFERENCE}: a new kind is refused by default.
         */
        public boolean makesComposeExecuteOrLoad() {
            return makesComposeExecuteOrLoad;
        }
    }

    /**
     * The findings that must stop a non-ADMIN from running {@code docker compose down} on {@code composeFile} (or the default
     * {@code compose.yaml} of {@code allowedDir}): every finding of the file policy except the data-file references.
     */
    public static List<ComposeFileViolation> executionRisks(Path composeFile, Path allowedDir) {
        return ComposeFilePolicy.typedViolations(composeFile, allowedDir, true).stream()
                .filter(v -> v.kind().makesComposeExecuteOrLoad()).toList();
    }
}
