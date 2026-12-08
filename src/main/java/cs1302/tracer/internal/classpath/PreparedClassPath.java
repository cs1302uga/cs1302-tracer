package cs1302.tracer.internal.classpath;

import cs1302.tracer.api.TraceClassPath;
import cs1302.tracer.internal.FileSelection;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileSystemLoopException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import org.apiguardian.api.API;

/**
 * One operation's ordered local dependency closure, archive views, and optional owned copies.
 * Manifest lookup uses original encountered locations; consumers receive only effective locations
 * and must not expand manifests again. Archive readers remain open until this owner closes.
 */
@API(status = API.Status.INTERNAL, since = "4.1.0")
public final class PreparedClassPath implements AutoCloseable {

    private final List<Path> entries;
    private final BinaryClassPath binaries;
    private Path directory;

    /**
     * Detaches prepared paths and accepts responsibility for any captured tree.
     *
     * @param entries Effective paths.
     * @param directory Owned capture directory, or null for borrowed inputs.
     * @param binaries Correlated archive views, or null during selection.
     */
    private PreparedClassPath(List<Path> entries, Path directory, BinaryClassPath binaries) {
        this.entries = List.copyOf(entries);
        this.directory = directory;
        this.binaries = binaries;
    } // PreparedClassPath

    /**
     * Selects dependencies, follows the local manifest closure, and optionally captures its contents.
     * No prepared view escapes on failure. Missing manifest references and invalid/non-file URLs are
     * ignored under local JAR semantics; missing explicit paths and present invalid archives fail.
     * Manifest directory URLs require a trailing slash; incompatible URL/file kinds are ignored.
     * Dependencies are deduplicated by normalized absolute path, retaining distinct physical aliases.
     *
     * @param configuration Immutable dependency selections and capture policy.
     * @return Owned operation-scoped dependency view.
     * @throws NullPointerException If configuration is null.
     * @throws ClassPathException If a selection, archive, link, or copy fails.
     * @throws IOException If temporary capture directory creation fails.
     */
    public static PreparedClassPath prepare(TraceClassPath configuration) throws IOException {
        return prepare(configuration, List.of(), BinaryClassPath::openArchive);
    } // prepare

    /**
     * Selects dependencies using optional caller-supplied entry labels for structured diagnostics.
     *
     * @param configuration Immutable dependency selections and capture policy.
     * @param entryLabels Optional display labels aligned with {@code configuration.entries()}, or empty to format
     *     entries directly from {@link TraceClassPath}.
     * @return Owned operation-scoped dependency view.
     * @throws NullPointerException If configuration or entryLabels is null.
     * @throws ClassPathException If a selection, archive, link, or copy fails.
     * @throws IOException If temporary capture directory creation fails.
     */
    public static PreparedClassPath prepare(TraceClassPath configuration, List<String> entryLabels) throws IOException {
        return prepare(configuration, entryLabels, BinaryClassPath::openArchive);
    } // prepare

    /**
     * Prepares the complete selection before acquiring archive readers through an internal I/O seam.
     * @param configuration Dependency selections and capture policy.
     * @param opener Archive reader factory.
     * @return Complete dependency owner.
     * @throws IOException If selection, copying, or archive opening fails.
     */
    static PreparedClassPath prepare(TraceClassPath configuration, BinaryClassPath.ArchiveOpener opener)
            throws IOException {
        return prepare(configuration, List.of(), opener);
    } // prepare

    /**
     * Prepares the complete selection before acquiring archive readers through an internal I/O seam.
     * @param configuration Dependency selections and capture policy.
     * @param entryLabels Optional display labels aligned with {@code configuration.entries()}.
     * @param opener Archive reader factory.
     * @return Complete dependency owner.
     * @throws IOException If selection, copying, or archive opening fails.
     */
    static PreparedClassPath prepare(TraceClassPath configuration, List<String> entryLabels,
            BinaryClassPath.ArchiveOpener opener) throws IOException {
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(entryLabels, "entryLabels");
        Path workingDirectory = Path.of("").toAbsolutePath().normalize();
        Deque<Dependency> pending = selections(configuration, entryLabels, workingDirectory);
        Path capture = configuration.copy() && !pending.isEmpty()
                ? Files.createTempDirectory("tracer-class-path-") : null;
        try (PreparedClassPath owner = new PreparedClassPath(List.of(), capture, null)) {
            List<Path> entries = new ArrayList<>();
            Set<Path> visited = new HashSet<>();
            while (!pending.isEmpty()) {
                Dependency dependency = pending.removeFirst();
                Path original = dependency.path();
                if (visited.contains(original)) {
                    continue;
                } // if
                BasicFileAttributes attributes = attributes(dependency);
                if (attributes == null) {
                    continue;
                } // if
                visited.add(original);
                Path effective = original;
                if (capture != null) {
                    effective = capture.resolve("entry-" + entries.size());
                    if (attributes.isDirectory()) {
                        ClassPathFiles.copyDirectory(original, effective, configuration.followLinks(),
                                dependency.entry());
                    } else {
                        copyFile(dependency, effective);
                    } // if
                } // if
                entries.add(effective);
                if (!attributes.isDirectory()) {
                    List<Dependency> references = manifestDependencies(dependency, effective);
                    for (int index = references.size() - 1; index >= 0; index--) {
                        pending.addFirst(references.get(index));
                    } // for
                } // if
            } // while
            PreparedClassPath result = new PreparedClassPath(entries, capture, BinaryClassPath.open(entries, opener));
            owner.directory = null;
            return result;
        } // try
    } // prepare

    /**
     * Returns the effective dependency search order, excluding the separately owned compilation output.
     *
     * @return Immutable dependency paths, valid until this view is closed.
     */
    public List<Path> entries() {
        return this.entries;
    } // entries

    /**
     * Returns the ordered host directory views of exactly the effective dependency entries.
     * @return Immutable roots valid until this owner closes.
     */
    public List<Path> binaryRoots() {
        return this.binaries.roots();
    } // binaryRoots

    /**
     * Closes archive readers before releasing captured files; borrowed inputs are never removed.
     * Cleanup attempts both resources and preserves secondary failures. Successful cleanup is idempotent.
     *
     * @throws IOException If an archive reader or captured file cannot be released.
     */
    @Override
    public void close() throws IOException {
        try {
            if (this.binaries != null) {
                this.binaries.close();
            } // if
        } catch (IOException | RuntimeException | Error failure) {
            try {
                this.deleteCopies();
            } catch (IOException | RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            } // try
            throw failure;
        } // try
        this.deleteCopies();
    } // close

    /**
     * Removes the owned capture tree without touching borrowed inputs.
     * @throws IOException If owned files cannot be removed.
     */
    private void deleteCopies() throws IOException {
        if (this.directory != null) {
            ClassPathFiles.deleteDirectory(this.directory);
            this.directory = null;
        } // if
    } // deleteCopies

    /**
     * Expands explicit selections while retaining supplied group positions.
     *
     * @param configuration Requested selections.
     * @param entryLabels Optional caller-supplied entry labels aligned with selections.
     * @param workingDirectory Preparation-time process working directory.
     * @return Pending explicit dependencies.
     * @throws IOException If pattern traversal fails.
     */
    private static Deque<Dependency> selections(TraceClassPath configuration, List<String> entryLabels,
            Path workingDirectory) throws IOException {
        Deque<Dependency> result = new ArrayDeque<>();
        List<TraceClassPath.Entry> requested = configuration.entries();
        for (int index = 0; index < requested.size(); index++) {
            TraceClassPath.Entry entry = requested.get(index);
            String label = entryLabel(entry, entryLabels, index);
            List<Path> paths;
            if (entry instanceof TraceClassPath.PathEntry literal) {
                paths = List.of(resolve(workingDirectory, literal.path(), label));
            } else {
                TraceClassPath.GlobEntry pattern = (TraceClassPath.GlobEntry) entry;
                paths = selectGlob(workingDirectory, pattern, label, configuration.followLinks());
            } // if
            for (Path path : paths) {
                result.addLast(new Dependency(path, label, true, false));
            } // for
        } // for
        return result;
    } // selections

    /**
     * Resolves a human-facing label for one requested selection, preferring an explicit caller label when present.
     *
     * @param entry Requested selection.
     * @param entryLabels Optional caller-supplied labels.
     * @param index Selection index.
     * @return Display label matching what the caller supplied.
     */
    static String entryLabel(TraceClassPath.Entry entry, List<String> entryLabels, int index) {
        if (index < entryLabels.size()) {
            return entryLabels.get(index);
        } // if
        if (entry instanceof TraceClassPath.PathEntry literal) {
            return literal.path().toString();
        } // if
        TraceClassPath.GlobEntry pattern = (TraceClassPath.GlobEntry) entry;
        String root = pattern.root().toString();
        if (root.isEmpty()) {
            return pattern.glob();
        } // if
        if (root.endsWith("/") || root.endsWith("\\")) {
            return root + pattern.glob();
        } // if
        return root + "/" + pattern.glob();
    } // entryLabel

    /**
     * Expands one glob selection and translates filesystem or empty-match failures into {@link ClassPathException}.
     *
     * @param workingDirectory Preparation-time working directory.
     * @param pattern Glob selection.
     * @param label Caller-supplied entry label.
     * @param followLinks Whether discovered links may be followed.
     * @return Matched dependency paths.
     * @throws ClassPathException If the root is absent, not a directory, unreadable, violates link policy, or has no
     *     matches.
     */
    private static List<Path> selectGlob(Path workingDirectory, TraceClassPath.GlobEntry pattern, String label,
            boolean followLinks) throws ClassPathException {
        Path root = resolve(workingDirectory, pattern.root(), label);
        try {
            return FileSelection.dependencies(root, pattern.glob(), followLinks);
        } catch (NoSuchFileException exception) {
            throw new ClassPathException(new ClassPathError(label, root.toString(), "not_found"),
                    "Class-path entry '" + label + "' was not found: " + root, exception);
        } catch (NotDirectoryException exception) {
            throw new ClassPathException(new ClassPathError(label, root.toString(), "not_a_directory"),
                    "Class-path glob root for '" + label + "' is not a directory: " + root, exception);
        } catch (FileSystemLoopException exception) {
            String failed = Objects.requireNonNullElse(exception.getFile(), root.toString());
            throw new ClassPathException(new ClassPathError(label, failed, "link_failure"),
                    "Cannot follow class-path symbolic link for '" + label + "': " + failed, exception);
        } catch (IllegalArgumentException exception) {
            throw new ClassPathException(new ClassPathError(label, root.toString(), "no_matches"),
                    "No class-path files match '" + label + "' under '" + root + "'", exception);
        } catch (IOException exception) {
            String prefix = "Cannot follow class-path symbolic link: ";
            String message = Objects.toString(exception.getMessage(), "");
            if (message.startsWith(prefix)) {
                String failed = message.substring(prefix.length());
                throw new ClassPathException(new ClassPathError(label, failed, "link_failure"), message, exception);
            } // if
            throw new ClassPathException(new ClassPathError(label, root.toString(), "io_error"),
                    "Cannot read class-path entry '" + label + "' (" + root + "): " + message, exception);
        } // try
    } // selectGlob

    /**
     * Resolves a host filesystem selection without collapsing physical aliases.
     *
     * @param workingDirectory Preparation-time working directory.
     * @param path Requested path.
     * @param label Caller-supplied entry label.
     * @return Absolute normalized path.
     * @throws ClassPathException If the path belongs to a non-host filesystem.
     */
    private static Path resolve(Path workingDirectory, Path path, String label) throws ClassPathException {
        if (path.getFileSystem() != FileSystems.getDefault()) {
            throw new ClassPathException(new ClassPathError(label, path.toString(), "nonlocal_filesystem"),
                    "Class-path entries require the host filesystem: " + path);
        } // if
        return workingDirectory.resolve(path).normalize();
    } // resolve

    /**
     * Copies one regular archive dependency into the job-owned capture directory.
     *
     * @param dependency Dependency being copied.
     * @param target Owned destination file.
     * @throws ClassPathException If copying fails.
     */
    private static void copyFile(Dependency dependency, Path target) throws ClassPathException {
        try {
            Files.copy(dependency.path(), target);
        } catch (IOException exception) {
            throw new ClassPathException(
                    new ClassPathError(dependency.entry(), dependency.path().toString(), "io_error"),
                    "Cannot copy class-path entry '" + dependency.entry() + "' (" + dependency.path() + "): "
                            + exception.getMessage(), exception);
        } // try
    } // copyFile

    /**
     * Validates one dependency while preserving Java's missing-manifest-target behavior.
     *
     * @param dependency Pending dependency with origin policy.
     * @return File attributes, or null for an absent or URL-kind-incompatible manifest dependency.
     * @throws ClassPathException If an explicit dependency is absent or an entry is not a directory or file.
     */
    private static BasicFileAttributes attributes(Dependency dependency) throws ClassPathException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(dependency.path(), BasicFileAttributes.class);
            if (!dependency.explicit() && dependency.directoryUrl() != attributes.isDirectory()) {
                return null;
            } // if
            if (!attributes.isDirectory() && !attributes.isRegularFile()) {
                throw new ClassPathException(
                        new ClassPathError(dependency.entry(), dependency.path().toString(), "not_a_file"),
                        "Class-path entry is not a directory or regular JAR file: " + dependency.path());
            } // if
            return attributes;
        } catch (NoSuchFileException exception) {
            if (dependency.explicit()) {
                throw new ClassPathException(
                        new ClassPathError(dependency.entry(), dependency.path().toString(), "not_found"),
                        "Class-path entry '" + dependency.entry() + "' was not found: " + dependency.path(),
                        exception);
            } // if
            return null;
        } catch (ClassPathException exception) {
            throw exception;
        } catch (IOException exception) {
            throw new ClassPathException(
                    new ClassPathError(dependency.entry(), dependency.path().toString(), "io_error"),
                    "Cannot read class-path entry '" + dependency.entry() + "' (" + dependency.path() + "): "
                            + exception.getMessage(), exception);
        } // try
    } // attributes

    /**
     * Reads captured manifest bytes while resolving their URLs against the original archive location.
     *
     * @param dependency Encountered archive dependency.
     * @param effective Archive bytes to read.
     * @return Local manifest references in declaration order.
     * @throws ClassPathException If the existing archive cannot be opened or its manifest cannot be read.
     */
    @SuppressWarnings("deprecation") // URL context resolution preserves the JDK's file:relative manifest semantics.
    private static List<Dependency> manifestDependencies(Dependency dependency, Path effective)
            throws ClassPathException {
        Path original = dependency.path();
        List<Dependency> result = new ArrayList<>();
        try (JarFile archive = new JarFile(effective.toFile())) {
            Manifest manifest = archive.getManifest();
            if (manifest == null) {
                return result;
            } // if
            String value = manifest.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
            if (value == null) {
                return result;
            } // if
            StringTokenizer references = new StringTokenizer(value);
            while (references.hasMoreTokens()) {
                String token = references.nextToken();
                try {
                    URL reference = new URL(original.toUri().toURL(), token);
                    String host = reference.getHost();
                    if ("file".equalsIgnoreCase(reference.getProtocol())) {
                        // Local JDK file lookup decodes getFile(), including any literal query component.
                        String authority = host.isEmpty() || "localhost".equalsIgnoreCase(host)
                                ? "" : "//" + reference.getAuthority();
                        URI local = new URI("file:" + authority + reference.getFile().replace("?", "%3F"));
                        result.add(new Dependency(Path.of(local).toAbsolutePath().normalize(), token, false,
                                reference.getFile().endsWith("/")));
                    } // if
                } catch (MalformedURLException | URISyntaxException | IllegalArgumentException ignored) {
                    // The JAR specification ignores invalid Class-Path URLs.
                } // try
            } // while
        } catch (IOException exception) {
            throw new ClassPathException(
                    new ClassPathError(dependency.entry(), original.toString(), "invalid_archive"),
                    "Cannot read class-path JAR '" + original + "': " + exception.getMessage(), exception);
        } // try
        return result;
    } // manifestDependencies

    /**
     * One encountered dependency and its missing-input policy.
     *
     * @param path Absolute normalized encountered path.
     * @param entry Caller-supplied entry label (or manifest {@code Class-Path} token).
     * @param explicit Whether absence is an error.
     * @param directoryUrl Whether a manifest URL requires a directory; unused for explicit paths.
     */
    private record Dependency(Path path, String entry, boolean explicit, boolean directoryUrl) {} // Dependency

} // PreparedClassPath
