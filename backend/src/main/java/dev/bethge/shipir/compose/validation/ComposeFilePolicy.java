package dev.bethge.shipir.compose.validation;

import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.common.util.PathValidationUtil;
import dev.bethge.shipir.common.util.SecureFiles;
import dev.bethge.shipir.compose.file.ComposeFileRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Parse;
import org.snakeyaml.engine.v2.events.AliasEvent;
import org.snakeyaml.engine.v2.events.CollectionStartEvent;
import org.snakeyaml.engine.v2.events.Event;
import org.snakeyaml.engine.v2.events.MappingEndEvent;
import org.snakeyaml.engine.v2.events.MappingStartEvent;
import org.snakeyaml.engine.v2.events.ScalarEvent;
import org.snakeyaml.engine.v2.events.SequenceEndEvent;
import org.snakeyaml.engine.v2.events.SequenceStartEvent;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Keeps non-ADMIN compose files from making the Shipir server read files outside the deployment directory (compose runs
 * on the Shipir host, not on the target host): {@code env_file} (all forms), {@code include} (path, env_file,
 * project_directory), {@code extends.file} and {@code secrets}/{@code configs} {@code file}. Works on the raw YAML because
 * compose inlines env_file contents into the resolved config, so those paths are not visible in
 * {@code config --format json}. Local included and extended files are followed. Every relative path in a file must stay
 * inside seen from <em>both</em> of these, and the existing targets of both readings are followed:
 * <ul>
 * <li>the file's own folder;</li>
 * <li>the project directory compose resolves against (verified with {@code docker compose config} 5.8.1): the entry file's
 * folder; in an included file the include entry's {@code project_directory}, else the folder of its first {@code path}
 * (every path of the entry, and nested includes, share it); in an extended file the folder of the referenced path (of a
 * symlink, not of its target).</li>
 * </ul>
 * The first is deliberately conservative: a path that leaves the directory only seen from its own folder is refused although
 * compose would stay inside, so a base computed differently than compose does can never widen access. A declared
 * {@code project_directory} must be an existing directory (compose silently uses another one otherwise). Compose removes
 * {@code ..} textually while the OS follows symlinks first, so both of these readings must stay inside as well. Paths are
 * resolved with symlinks; variable interpolation, {@code ~} and URLs are rejected because their value cannot be known here.
 * The work per run is bounded (path segments resolved, findings collected); beyond that the file is refused.
 * The whole tree is walked, so anchors defined anywhere and merge keys of mappings ({@code <<: *x}) cannot hide an
 * entry (conservative: an {@code env_file} key anywhere counts). Jackson does not expand aliases used as values (it
 * yields the anchor name), so {@link #aliasViolations} rejects, at YAML event level, every alias used as a value inside
 * or under {@code env_file}/{@code include}/{@code extends}/{@code secrets}/{@code configs}/{@code file}/{@code path}/
 * {@code project_directory}/{@code provider} (a provider service runs an executable on the Shipir host), and any merge key in such a context or at the document root. Aliases elsewhere
 * ({@code image: *img}, {@code <<: *defaults} in a service) stay allowed.
 * <p>Compose drops a {@code !reset} node while the tree keeps its value, so at or below {@code include} it is refused: it
 * could give compose another project directory than the one checked here ({@code include: !reset null} excepted).
 * Elsewhere it only makes compose read less.
 *
 * <p>Graph hash interaction (shipr-kqbc.53, shipr-kqbc.56): {@code unhashedReferences} returns every violation, so a
 * variable ({@code $}), {@code ~}, remote or outside-the-deployment-directory reference counts as a reference the graph
 * hash does not cover. An ADMIN deploy with such a reference stores no {@code graph_hash}
 * ({@code DeploymentService.referencesUnhashedPaths}), and its system runs are restricted, with no fallback. Pinned by
 * {@code GraphHashVariableReferencesTest}. Strict policy is unchanged.
 */
final class ComposeFilePolicy {

    private static final int MAX_DEPTH = 8;
    /**
     * Cap on scans of already scanned files under another project directory, over all files. It bounds includes that keep
     * producing new directories (e.g. through self-pointing symlinks) without limiting how many files a project has.
     */
    private static final int MAX_EXTRA_BASES = 128;
    /** Path segments resolved per run, over all references and both bases: about 20000 ordinary paths. */
    private static final int MAX_SEGMENTS = 200_000;
    private static final int MAX_PATH_CHARS = 4096;
    private static final int MAX_FINDINGS = 100;
    private static final YAMLMapper YAML = YAMLMapper.builder().build();

    private final Path allowed;
    private final boolean failClosed;
    private final Set<ComposeFileViolation> violations = new LinkedHashSet<>(); // a file scanned twice reports once

    private void add(ComposeFileViolation.Kind kind, String message) {
        if (exhausted) {
            return;
        }
        if (violations.size() >= MAX_FINDINGS && !violations.contains(new ComposeFileViolation(kind, message))) {
            exhaust("too many findings, the rest is not checked");
            return;
        }
        violations.add(new ComposeFileViolation(kind, message));
    }

    /** Stops all further work. The finding is an execution risk, so nothing unchecked passes stop or delete either. */
    private void exhaust(String reason) {
        exhausted = true;
        violations.add(new ComposeFileViolation(ComposeFileViolation.Kind.TOO_LARGE_TO_CHECK, reason));
    }

    private boolean exhausted;
    private int segments;

    /** A file is analysed once per project directory: its relative paths mean something else under another one. */
    private record Visit(Path file, Path projectDir) {}

    private final Set<Visit> visited = new HashSet<>();
    private final Set<Path> scannedFiles = new HashSet<>();
    private int extraBases;
    /** What each file says, so that it is read and parsed once however many project directories it is loaded with. */
    private final Map<Path, List<Action>> parsed = new HashMap<>();

    /** The two directories a file's relative paths are checked against (see class doc). */
    private record Bases(Path projectDir, Path ownDir) {}

    /** One thing a file says that has to be checked. */
    private interface Action {
        void apply(Bases at, int depth);
    }

    /**
     * A checked local reference.
     *
     * @param path           the path as compose writes it down ({@code ..} removed textually, against the project directory)
     * @param composeTargets the textual and the OS reading against the project directory, symlinks resolved
     * @param targets        those plus the readings against the file's own folder: everything that is followed
     */
    private record Ref(Path path, List<Path> composeTargets, List<Path> targets) {}

    private ComposeFilePolicy(Path allowed, boolean failClosed) {
        this.allowed = allowed;
        this.failClosed = failClosed;
    }

    /**
     * @param composeFile the compose file (inside {@code allowedDir})
     * @param allowedDir  the deployment directory every referenced file must stay in
     * @param failClosed  report a file that cannot be parsed as a violation: "cannot be analysed" (true) or the {@link ComposeFileUnparseable} marker (false)
     */
    static List<String> violations(Path composeFile, Path allowedDir, boolean failClosed) {
        return typedViolations(composeFile, allowedDir, failClosed).stream().map(ComposeFileViolation::message).toList();
    }

    /** Like {@link #violations}, with the kind of each finding. */
    static List<ComposeFileViolation> typedViolations(Path composeFile, Path allowedDir, boolean failClosed) {
        Path realAllowed = ComposeSecurityPolicy.real(allowedDir);
        if (realAllowed == null) {
            return List.of(new ComposeFileViolation(ComposeFileViolation.Kind.DIRECTORY_UNRESOLVED,
                    "deployment directory cannot be resolved"));
        }
        ComposeFilePolicy policy = new ComposeFilePolicy(realAllowed, failClosed);
        policy.scanEntry(composeFile);
        return List.copyOf(policy.violations);
    }

    /**
     * Targets of {@code env_file}/{@code include}/{@code extends}/... that resolve into one of {@code unhashed} (paths the
     * graph hash skips), as {@code "<what> <raw>: ..."} lines. Fails closed on files that cannot be analysed.
     */
    static List<String> unhashedReferences(Path composeFile, Path dir, List<Path> unhashed) {
        Path realAllowed = ComposeSecurityPolicy.real(dir);
        if (realAllowed == null) {
            return List.of("deployment directory cannot be resolved");
        }
        ComposeFilePolicy policy = new ComposeFilePolicy(realAllowed, true);
        policy.unhashed = unhashed;
        policy.scanEntry(composeFile);
        return policy.violations.stream().map(ComposeFileViolation::message).toList();
    }

    /**
     * References that compose reads as data (never executes, never loads as compose): the only findings a stop/delete may ignore.
     * Everything else ({@code include}, {@code extends}, {@code include project_directory}, any new reference type) is a source
     * reference and refused by default.
     */
    private static final Set<String> DATA_FILE_WHATS = Set.of("env_file", "label_file", "secrets file", "configs file");

    private static final String UNHASHED_NOTE = ": points into a path the deploy hash does not cover";
    private List<Path> unhashed = List.of();

    private void scanEntry(Path composeFile) {
        Path file = composeFile.toAbsolutePath().normalize();
        scan(file, file.getParent(), 0); // compose runs with --project-directory = the folder of the compose file
    }

    private void scan(Path file, Path projectDir, int depth) {
        Path real = ComposeSecurityPolicy.real(file);
        if (exhausted || real == null || !visited.add(new Visit(real, projectDir))) {
            return;
        }
        if (!scannedFiles.add(real) && ++extraBases > MAX_EXTRA_BASES) {
            add(ComposeFileViolation.Kind.NESTING_TOO_DEEP, "include: too many project directories for the same files");
            return;
        }
        if (depth > MAX_DEPTH) {
            add(ComposeFileViolation.Kind.NESTING_TOO_DEEP, "include nesting too deep");
            return;
        }
        if (!real.startsWith(allowed) || real.equals(allowed)) {
            // only the entry compose file can get here (checked references are inside already): never read it
            add(ComposeFileViolation.Kind.ENTRY_OUTSIDE, "compose file " + display(file) + " is outside the deployment directory");
            return;
        }
        List<Action> actions = parsed.get(real);
        if (actions == null) {
            actions = load(file, real);
            parsed.put(real, actions);
        }
        Bases at = new Bases(projectDir, file.getParent());
        for (Action action : actions) {
            if (exhausted) {
                return;
            }
            action.apply(at, depth);
        }
    }

    /** Reads and parses {@code file}; what cannot be analysed is reported here, once. */
    private List<Action> load(Path file, Path real) {
        String name = display(file);
        JsonNode root;
        try {
            String text = read(real);
            if (documentCount(text) > 1) {
                // compose-go loads and merges every document; do not rely on Jackson refusing trailing documents
                throw new IllegalArgumentException("multi-document YAML");
            }
            java.util.Optional<List<String>> aliases = aliasViolations(text);
            aliases.ifPresent(list -> list.forEach(a -> add(ComposeFileViolation.Kind.ALIAS, name + ": " + a)));
            root = YAML.readTree(text);
            if (aliases.isEmpty()) {
                // the event pass failed although Jackson parsed the file: never pass what could not be checked
                add(ComposeFileViolation.Kind.ALIAS_UNCHECKED, name + ": YAML could not be checked for aliases");
            }
        } catch (Refused e) {
            // never accepted unscanned, whatever failClosed says: the file exists but the policy may not read it
            add(ComposeFileViolation.Kind.UNANALYSED, "compose file " + name + " cannot be analysed");
            return List.of();
        } catch (IOException | RuntimeException e) {
            if (Files.exists(file)) {
                // lenient pass: compose may still accept what Jackson rejects, so it must not run; strict: fail closed
                add(failClosed ? ComposeFileViolation.Kind.UNANALYSED : ComposeFileViolation.Kind.UNPARSEABLE, failClosed
                        ? "compose file " + name + " cannot be analysed"
                        : ComposeFileUnparseable.violation(name));
            }
            return List.of();
        }
        List<Action> actions = new ArrayList<>();
        walk(root, actions, true);
        return actions;
    }

    /**
     * Reads {@code real} (a symlink-resolved path inside {@link #allowed}) through {@link SecureFiles}: containment is
     * validated by {@link PathValidationUtil}, and the parents and the leaf are opened without following links, so a
     * link swapped in after the resolution is refused instead of followed.
     */
    private String read(Path real) throws IOException {
        String rel = allowed.relativize(real).toString().replace(File.separatorChar, '/');
        try {
            PathValidationUtil.resolve(allowed, rel);
            try (SecureFiles.Parent parent = SecureFiles.openParent(allowed, rel, false, null)) {
                byte[] bytes = parent.dir().readAll(parent.name(), ComposeFileRepository.MAX_FILE_BYTES);
                if (bytes.length > ComposeFileRepository.MAX_FILE_BYTES) {
                    throw new Refused(null);
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } catch (PathValidationException | SecureFiles.NotRegularFileException e) {
            throw new Refused(e);
        }
    }

    /** The read was refused (path rejected, link met, over the size cap): not a missing file, so never skipped silently. */
    private static final class Refused extends IOException {
        Refused(Throwable cause) {
            super("read refused", cause);
        }
    }

    private static final Set<String> PATH_KEYS = Set.of("env_file", "label_file", "include", "extends", "secrets",
            "configs", "file", "path", "project_directory", "provider");

    private static final String STR_TAG = "tag:yaml.org,2002:str";

    /** Tags that leave a value's text as written: compose's own !reset/!override and the core scalar tags (not !!binary). */
    private static final Set<String> VALUE_TAGS = Set.of("!reset", "!override", STR_TAG, "tag:yaml.org,2002:int",
            "tag:yaml.org,2002:bool", "tag:yaml.org,2002:float", "tag:yaml.org,2002:null");

    private static final String MERGE_TAG = "tag:yaml.org,2002:merge";

    private static final String RESET_TAG = "!reset";
    private static final String RESET_REFUSED = "!reset is not allowed at or below include";

    private static final class Frame {
        final boolean mapping;
        final boolean sensitive;
        final boolean root;
        final boolean include;
        int children;
        String lastKey = "";

        Frame(boolean mapping, boolean sensitive, boolean root, boolean include) {
            this.mapping = mapping;
            this.sensitive = sensitive;
            this.root = root;
            this.include = include;
        }

        boolean inValuePosition() {
            return mapping && children % 2 == 1;
        }

        /** Whether the next child of this frame is the top-level {@code include} value or lies below it. */
        boolean childInInclude() {
            return include || root && inValuePosition() && "include".equals(lastKey);
        }
    }

    /**
     * Number of YAML documents in {@code yaml}, counted at event level (independent of Jackson's settings). A parse error
     * counts as 2 so the caller refuses the file.
     */
    static int documentCount(String yaml) {
        int count = 0;
        try {
            for (Event event : new Parse(LoadSettings.builder().build()).parseString(yaml)) {
                if (event instanceof org.snakeyaml.engine.v2.events.DocumentStartEvent) {
                    count++;
                }
            }
        } catch (RuntimeException e) {
            return 2;
        }
        return count;
    }

    /**
     * Constructs a file-path check cannot see through (see class doc). Conservative: reject an alias that is a value of a
     * path-relevant key, nested anywhere below one, or a mapping key; and reject any merge key ({@code <<}, in any form:
     * alias, inline mapping, list, nested) directly in the root mapping or below a path-relevant key, since merged
     * {@code include}/{@code secrets}/{@code configs}/{@code file}/{@code path} entries would not be checked at their usual position.
     * Returns empty when the event pass itself fails; the caller then decides (violation if Jackson parsed the file).
     */
    static java.util.Optional<List<String>> aliasViolations(String yaml) {
        List<String> found = new ArrayList<>();
        Deque<Frame> stack = new ArrayDeque<>();
        try {
            for (Event event : new Parse(LoadSettings.builder().build()).parseString(yaml)) {
                if (event instanceof MappingStartEvent || event instanceof SequenceStartEvent) {
                    Frame parent = stack.peek();
                    boolean value = parent != null && parent.inValuePosition();
                    boolean sensitive = parent != null && (parent.sensitive || (value && PATH_KEYS.contains(parent.lastKey)));
                    boolean root = parent == null && event instanceof MappingStartEvent;
                    boolean include = parent != null && parent.childInInclude();
                    if (include && ((CollectionStartEvent) event).getTag().filter(RESET_TAG::equals).isPresent()) {
                        found.add(RESET_REFUSED);
                    }
                    if (parent != null) {
                        parent.children++;
                    }
                    stack.push(new Frame(event instanceof MappingStartEvent, sensitive, root, include));
                } else if (event instanceof MappingEndEvent || event instanceof SequenceEndEvent) {
                    stack.pop();
                } else if (event instanceof AliasEvent alias) {
                    Frame parent = stack.peek();
                    if (parent != null) {
                        boolean value = parent.inValuePosition();
                        boolean bad = parent.sensitive
                                || (parent.mapping && !value) // alias as a mapping key could spell "env_file"
                                || (value && PATH_KEYS.contains(parent.lastKey));
                        if (bad) {
                            found.add("YAML alias *" + alias.getAlias() + " is not allowed here (file paths must be literal)");
                        }
                        parent.children++;
                    }
                } else if (event instanceof ScalarEvent scalar) {
                    Frame parent = stack.peek();
                    if (parent != null) {
                        boolean key = parent.mapping && parent.children % 2 == 0;
                        boolean pathValue = parent.sensitive || (!key && parent.mapping && PATH_KEYS.contains(parent.lastKey));
                        // tags are resolved by the parser, so %TAG handles and verbatim !<...> forms arrive as full names
                        boolean badTag = scalar.getTag().filter(t -> key
                                ? !STR_TAG.equals(t) && !MERGE_TAG.equals(t)
                                : !VALUE_TAGS.contains(t)).isPresent();
                        if ((key || pathValue) && badTag) {
                            // compose-go decodes e.g. a !!binary key to another key name; the checks below would not see it
                            found.add("explicit YAML tags are not allowed on keys or file-path values");
                        }
                        // "include: !reset null" itself removes the whole key and names no path, so it stays allowed
                        boolean clearsInclude = parent.root && Set.of("", "~", "null").contains(scalar.getValue());
                        if (parent.childInInclude() && !clearsInclude && scalar.getTag().filter(RESET_TAG::equals).isPresent()) {
                            found.add(RESET_REFUSED);
                        }
                        if (key) {
                            parent.lastKey = scalar.getValue();
                            if ((parent.root || parent.sensitive)
                                    && ("<<".equals(scalar.getValue()) || scalar.getTag().filter(MERGE_TAG::equals).isPresent())) {
                                found.add("merge keys at the top level or under file-path keys are not allowed here");
                            }
                        }
                        parent.children++;
                    }
                }
            }
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(found);
    }

    private void walk(JsonNode node, List<Action> actions, boolean top) {
        if (node.isArray()) {
            node.forEach(child -> walk(child, actions, false));
            return;
        }
        if (!node.isObject()) {
            return;
        }
        node.propertyStream().forEach(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            switch (key) {
                case "env_file", "label_file" -> dataFiles(pathsOf(value), key, actions);
                case "provider" -> {
                    // a provider service makes compose execute a binary (or plugin) on the Shipir host (Compose 2.36+)
                    if (value.isObject() && value.has("type")) {
                        actions.add((at, depth) -> add(ComposeFileViolation.Kind.PROVIDER,
                                "provider services are not allowed (they run an executable on the Shipir host)"));
                    }
                }
                case "extends" -> {
                    if (value.isObject() && value.has("file")) {
                        List<String> files = pathsOf(value.get("file"));
                        actions.add((at, depth) -> files.forEach(p -> {
                            Ref ref = checkLocalSource(p, at, "extends file");
                            if (ref != null) {
                                follow(ref, ref.path().getParent(), depth);
                            }
                        }));
                    }
                }
                case "include" -> {
                    if (top) {
                        include(value, actions);
                    }
                }
                case "secrets", "configs" -> {
                    if (top && value.isObject()) {
                        value.forEach(def -> dataFiles(pathsOf(def.path("file")), key + " file", actions));
                    }
                }
                default -> { }
            }
            walk(value, actions, false);
        });
    }

    private void dataFiles(List<String> paths, String what, List<Action> actions) {
        if (!paths.isEmpty()) {
            actions.add((at, depth) -> paths.forEach(p -> check(p, at, what)));
        }
    }

    private void include(JsonNode include, List<Action> actions) {
        for (JsonNode entry : include.isArray() ? include : List.of(include)) {
            if (entry.isTextual()) {
                String path = entry.asString();
                actions.add((at, depth) -> {
                    Ref ref = checkLocalSource(path, at, "include");
                    if (ref != null) {
                        follow(ref, ref.path().getParent(), depth);
                    }
                });
            } else if (entry.isObject()) {
                // an include entry's env_file is covered by the generic env_file check in walk()
                boolean pathList = isPathList(entry.get("path"));
                List<String> paths = pathsOf(entry.get("path"));
                JsonNode declared = entry.get("project_directory");
                actions.add((at, depth) -> {
                    if (!pathList) {
                        add(ComposeFileViolation.Kind.SOURCE_REFERENCE, "include path must be a path or a list of paths");
                    }
                    List<Ref> refs = paths.stream().map(p -> checkLocalSource(p, at, "include")).toList();
                    Path projectDir = includeProjectDir(declared, refs, at);
                    if (projectDir != null) { // else the include is refused already and its paths have no known base
                        refs.stream().filter(Objects::nonNull).forEach(ref -> follow(ref, projectDir, depth));
                    }
                });
            }
        }
    }

    /** The directory compose resolves everything in an include entry's files against, or null if the entry is refused. */
    private Path includeProjectDir(JsonNode declared, List<Ref> paths, Bases at) {
        if (declared == null || declared.isNull() || declared.isTextual() && declared.asString().isEmpty()) {
            return paths.isEmpty() || paths.getFirst() == null ? null : paths.getFirst().path().getParent();
        }
        if (!declared.isTextual() || declared.asString().isBlank()) {
            add(ComposeFileViolation.Kind.SOURCE_REFERENCE, "include project_directory must be a path");
            return null;
        }
        Ref ref = check(declared.asString(), at, "include project_directory");
        if (ref == null) {
            return null;
        }
        if (!ref.composeTargets().stream().allMatch(Files::isDirectory)) {
            add(ComposeFileViolation.Kind.SOURCE_REFERENCE,
                    "include project_directory " + declared.asString() + ": not an existing directory");
            return null;
        }
        return ref.path();
    }

    private static boolean isPathList(JsonNode path) {
        if (path == null || path.isArray() && path.isEmpty()) {
            return false;
        }
        for (JsonNode item : path.isArray() ? path : List.of(path)) {
            if (!item.isTextual() || item.asString().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * For {@code include} and {@code extends.file} Compose treats {@code oci://}, {@code git@host:x/y}, {@code https://...}
     * and the {@code github.com/x/y} shorthand as remote sources and fetches them from the network on the Shipir host.
     * Only plain local paths are allowed: no {@code :} and no {@code github.com/} prefix. Verified with
     * {@code docker compose config} (v5.1.3): {@code github.com/...} is the only host-like form Compose treats as remote;
     * {@code conf.d/a.yaml}, {@code my.app/base.yaml}, {@code gitlab.com/x/y.yaml} and {@code ghcr.io/x/y} are plain local paths
     * (deliberately no longer rejected). {@code GitHub.com/} and {@code ./github.com/} are rejected fail-closed although
     * Compose treats them as local. A broader
     * "dot in first segment" heuristic would wrongly reject those local paths.
     */
    private Ref checkLocalSource(String raw, Bases at, String what) {
        String first = raw.startsWith("./") ? raw.substring(2) : raw;
        boolean githubShorthand = first.regionMatches(true, 0, "github.com/", 0, "github.com/".length());
        if (raw.contains(":") || githubShorthand) {
            add(ComposeFileViolation.Kind.REMOTE_SOURCE, what + " " + raw + ": remote sources are not allowed");
            return null;
        }
        return check(raw, at, what);
    }

    private void follow(Ref ref, Path projectDir, int depth) {
        for (Path target : ref.targets()) {
            if (Files.exists(target)) { // a non-regular file is reported by scan's read, not skipped
                scan(target, projectDir, depth + 1);
            }
        }
    }

    /** Text values of a string, a list of strings, or the {@code path} of an object / list of objects. */
    private static List<String> pathsOf(JsonNode node) {
        List<String> paths = new ArrayList<>();
        if (node == null) {
            return paths;
        }
        if (node.isTextual()) {
            paths.add(node.asString());
        } else if (node.isArray()) {
            node.forEach(child -> paths.addAll(pathsOf(child)));
        } else if (node.isObject() && node.has("path")) {
            paths.addAll(pathsOf(node.get("path")));
        }
        return paths;
    }

    /**
     * Containment is decided here on {@link ComposeSecurityPolicy#real} rather than {@link PathValidationUtil}: the
     * resolution must follow {@code ..} after a symlink the way the OS does and accept a {@code ..} that lands inside the
     * directory, which {@link PathValidationUtil} rejects outright. The read itself ({@link #read}) goes through
     * PathValidationUtil and SecureFiles.
     *
     * <p>Records a violation unless the path stays in the allowed directory against both bases, each both as compose writes
     * it down ({@code ..} removed textually) and as the OS would read it unchanged; returns the reference when it does.
     */
    private Ref check(String raw, Bases at, String what) {
        ComposeFileViolation.Kind kind = DATA_FILE_WHATS.contains(what) ? ComposeFileViolation.Kind.DATA_FILE_REFERENCE : ComposeFileViolation.Kind.SOURCE_REFERENCE;
        if (exhausted || raw.isEmpty()) {
            return null;
        }
        if (raw.length() > MAX_PATH_CHARS) {
            add(kind, what + ": path is too long");
            return null;
        }
        if (raw.contains("$") || raw.startsWith("~") || raw.contains("://")) {
            add(kind, what + " " + raw + ": variables, ~ and URLs are not allowed");
            return null;
        }
        Path written = null;
        List<Path> composeTargets = new ArrayList<>(2);
        List<Path> targets = new ArrayList<>(4);
        try {
            for (Path base : at.projectDir().equals(at.ownDir()) ? List.of(at.projectDir()) : List.of(at.projectDir(), at.ownDir())) {
                Path asRead = base.resolve(raw);
                segments += asRead.getNameCount();
                if (segments > MAX_SEGMENTS) {
                    exhaust("too many file references, the rest is not checked");
                    return null;
                }
                Path textual = asRead.normalize();
                targets.add(ComposeSecurityPolicy.real(textual));
                targets.add(ComposeSecurityPolicy.real(asRead));
                if (written == null) { // the project directory comes first: compose's reading
                    written = textual;
                    composeTargets.addAll(targets);
                }
            }
        } catch (RuntimeException e) {
            add(kind, what + " " + raw + ": invalid path");
            return null;
        }
        if (targets.stream().anyMatch(t -> t == null || !t.startsWith(allowed))) {
            add(kind, what + " " + raw + ": outside the deployment directory");
            return null;
        }
        if (targets.stream().anyMatch(t -> unhashed.stream().anyMatch(t::startsWith))) {
            add(kind, what + " " + raw + UNHASHED_NOTE);
            return null;
        }
        return new Ref(written, composeTargets, targets.stream().distinct().toList());
    }

    private String display(Path file) {
        Path real = ComposeSecurityPolicy.real(file);
        return real != null && real.startsWith(allowed) ? allowed.relativize(real).toString() : file.getFileName().toString();
    }
}
