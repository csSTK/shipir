package dev.bethge.shipir.compose;

import dev.bethge.shipir.common.util.PathValidationException;
import dev.bethge.shipir.common.util.PathValidationUtil;
import dev.bethge.shipir.compose.execution.ComposeOptions;
import tools.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * What a run builds before {@code up}: every service with {@code build:}, except one that also names an {@code image} and
 * whose local build context or Dockerfile is not there. That one stays with {@code up}, which pulls the image (a compose
 * file pasted without its sources).
 *
 * @param build   what {@code compose build} is asked to do
 * @param skipped services left to {@code up} because their sources are missing
 */
record BuildTargets(Build build, List<String> skipped) {

    /** "Nothing" and "all" are separate cases, so an empty list of names can never stand for either. */
    sealed interface Build {
    }

    record Nothing() implements Build {
    }

    /** {@code compose build} without service arguments: nothing has to be left out, so no name is needed. */
    record All() implements Build {
    }

    record Only(List<String> services) implements Build {
        Only {
            if (services.isEmpty()) {
                throw new IllegalArgumentException("No service to build");
            }
            services = List.copyOf(services);
        }
    }

    /** Some service has to be left out, but these cannot be named in a command: building only the rest would skip them. */
    record Unnameable(List<String> services) implements Build {
    }

    static BuildTargets of(JsonNode config, Path deploymentDir) {
        Path root = deploymentDir.toAbsolutePath().normalize();
        List<String> build = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        config.path("services").propertyStream().forEach(entry -> {
            JsonNode section = entry.getValue().path("build");
            if (!section.isObject()) {
                return;
            }
            boolean hasImage = !entry.getValue().path("image").asString("").isBlank();
            (hasImage && sourcesMissing(section, root) ? skipped : build).add(entry.getKey());
        });
        return new BuildTargets(toBuild(build, !skipped.isEmpty()), List.copyOf(skipped));
    }

    private static Build toBuild(List<String> build, boolean leaveOut) {
        if (build.isEmpty()) {
            return new Nothing();
        }
        if (!leaveOut) {
            return new All();
        }
        List<String> unnameable = build.stream().filter(n -> !ComposeOptions.NAME.matcher(n).matches()).toList();
        return unnameable.isEmpty() ? new Only(build) : new Unnameable(unnameable);
    }

    /** A remote context counts as present; an inline Dockerfile needs only the context. */
    private static boolean sourcesMissing(JsonNode section, Path root) {
        try {
            // compose resolves a local context to an absolute path; anything else is a URL or another kind of reference
            Path context = Path.of(section.path("context").asString(""));
            if (!context.isAbsolute()) {
                return false;
            }
            if (missing(root, context)) {
                return true;
            }
            return section.path("dockerfile_inline").isMissingNode()
                    && missing(root, context.resolve(section.path("dockerfile").asString("Dockerfile")));
        } catch (java.nio.file.InvalidPathException e) {
            return false;
        }
    }

    /**
     * Whether {@code target} is absent inside {@code root}. A path that leaves the directory or goes through a link is not
     * looked at and counts as present, so compose and the run policy decide about it.
     */
    private static boolean missing(Path root, Path target) {
        Path normalized = target.normalize();
        if (!normalized.startsWith(root) || normalized.equals(root)) {
            return false;
        }
        Path relative = root.relativize(normalized);
        Path current = root;
        for (Path part : relative) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                return false;
            }
        }
        try {
            return Files.notExists(PathValidationUtil.resolve(root, relative.toString()));
        } catch (PathValidationException e) {
            return false;
        }
    }
}
