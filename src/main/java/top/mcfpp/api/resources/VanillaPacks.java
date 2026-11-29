package top.mcfpp.api.resources;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Reads the effective data or assets tree of a vanilla pack for a single game version. */
public final class VanillaPacks {
    private VanillaPacks() {}

    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]*");
    private static final Set<String> DEPENDENCY_FIELDS = Set.of("id", "kind", "path", "bundle");

    public enum Kind {
        DATAPACK("datapack", "data"), RESOURCEPACK("resourcepack", "assets");

        public final String configName;
        public final String directory;

        Kind(String configName, String directory) {
            this.configName = configName;
            this.directory = directory;
        }

        public boolean assets() { return this == RESOURCEPACK; }
    }

    public record Dependency(String id, Kind kind, Path path, boolean bundle) {
        public Dependency {
            require(id != null && ID.matcher(id).matches(), "Invalid pack id: " + id);
            Objects.requireNonNull(kind, "kind");
            path = path.toAbsolutePath().normalize();
        }

        public String overlay() { return "mcfpp_dep_" + id; }

        public Map<String, Object> model() {
            return Map.of("id", id, "kind", kind.configName, "path", path.toString(), "bundle", bundle);
        }
    }

    public static List<Dependency> dependencies(Object value, Path base) {
        if (value == null) return List.of();
        var result = new ArrayList<Dependency>();
        var ids = new HashSet<String>();
        for (Object item : array(value, "packs")) {
            var fields = object(item, "packs entry");
            String id = string(fields.get("id"), "packs.id");
            String label = "packs." + id;
            require(ids.add(id), "Duplicate pack id: " + id);
            require(DEPENDENCY_FIELDS.containsAll(fields.keySet()), label + ": unknown option");
            Kind kind = switch (string(fields.get("kind"), label + ".kind")) {
                case "datapack" -> Kind.DATAPACK;
                case "resourcepack" -> Kind.RESOURCEPACK;
                default -> throw new IllegalArgumentException(label + ".kind must be datapack or resourcepack");
            };
            Object bundle = fields.containsKey("bundle") ? fields.get("bundle") : true;
            require(bundle instanceof Boolean, label + ".bundle must be a boolean");
            result.add(new Dependency(id, kind, base.resolve(string(fields.get("path"), label + ".path")), (Boolean) bundle));
        }
        return List.copyOf(result);
    }

    @FunctionalInterface
    public interface EntryReader {
        void read(String relative, InputStream input) throws IOException;
    }

    /** Entries map payload paths to their original paths within the input pack. */
    public record Pack(Path path, Kind kind, boolean archive, Map<String, String> entries) {
        public String origin(String relative) {
            String source = Objects.requireNonNull(entries.get(relative), relative);
            return archive ? path + "!/" + source : path.resolve(source).toString();
        }

        public void readEntries(Iterable<String> paths, EntryReader reader) throws IOException {
            try (ZipFile zip = archive ? new ZipFile(path.toFile()) : null) {
                for (String relative : paths) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    String source = Objects.requireNonNull(entries.get(relative), relative);
                    try (InputStream input = zip == null
                            ? Files.newInputStream(path.resolve(source), LinkOption.NOFOLLOW_LINKS)
                            : zip.getInputStream(zip.getEntry(source))) {
                        reader.read(relative, input);
                    }
                }
            }
        }

        public Map<String, Path> navigationFiles(Path cache) throws IOException {
            var result = new LinkedHashMap<String, Path>();
            var keys = entries.keySet().stream().filter(relative ->
                    PackResources.definition(relative, kind.assets()) != null || soundCatalog(relative, kind.assets())).toList();
            if (!archive) {
                keys.forEach(relative -> result.put(relative, path.resolve(entries.get(relative))));
                return result;
            }
            Path root = cache.resolve(digest(path)).resolve(kind.directory);
            keys.forEach(relative -> result.put(relative, root.resolve(entries.get(relative))));
            readEntries(keys.stream().filter(relative -> !Files.isRegularFile(result.get(relative), LinkOption.NOFOLLOW_LINKS)).toList(),
                    (relative, input) -> writeCached(result.get(relative), input));
            return result;
        }
    }

    public static boolean soundCatalog(String relative, boolean assets) {
        return assets && relative.endsWith("/sounds.json") && relative.indexOf('/') == relative.lastIndexOf('/');
    }

    public static Pack open(Dependency dependency, String version) {
        try {
            require(!dependency.bundle || PackFormat.overlays(version), "Bundling packs requires Minecraft 1.20.2 or later; set bundle = false");
            return open(dependency.path, dependency.kind, version, dependency.bundle);
        } catch (IOException | IllegalArgumentException failure) {
            throw new IllegalArgumentException("Pack '" + dependency.id + "' (" + dependency.path + "): " + failure.getMessage(), failure);
        }
    }

    public static Pack open(Path path, Kind kind, String version) throws IOException {
        return open(path, kind, version, false);
    }

    /** Copies a generated pack's active payload for consumers that accept a single flat tree. */
    public static boolean flatten(Path source, Path destination, Kind kind, String version) throws IOException {
        if (!hasOverlays(source)) return false;
        Path meta = source.resolve("pack.mcmeta");
        var pack = open(source, kind, version, false);
        Files.createDirectories(destination);
        Files.copy(meta, destination.resolve("pack.mcmeta"), StandardCopyOption.REPLACE_EXISTING);
        Path root = destination.resolve(kind.directory);
        pack.readEntries(pack.entries.keySet(), (relative, input) -> {
            Path target = root.resolve(relative);
            Files.createDirectories(target.getParent());
            Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
        });
        return true;
    }

    public static FlatCopy flatCopy(Path source, Kind kind, String version) throws IOException {
        if (!hasOverlays(source)) return new FlatCopy(source, false);
        var copy = new FlatCopy(Files.createTempDirectory("mcfpp-flat-pack-"), true);
        try {
            if (!flatten(source, copy.path, kind, version)) throw new IOException("Pack changed during preparation: " + source);
            return copy;
        } catch (IOException | RuntimeException failure) {
            try { copy.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public static final class FlatCopy implements AutoCloseable {
        private final Path path;
        private final boolean temporary;

        private FlatCopy(Path path, boolean temporary) {
            this.path = path;
            this.temporary = temporary;
        }

        public Path path() { return path; }

        @Override public void close() throws IOException {
            if (!temporary || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
            try (var entries = Files.walk(path)) {
                for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(entry);
            }
        }
    }

    private static boolean hasOverlays(Path source) throws IOException {
        Path meta = source.resolve("pack.mcmeta");
        return Files.isRegularFile(meta) && metadata(Files.readString(meta)).containsKey("overlays");
    }

    private static Pack open(Path path, Kind kind, String version, boolean bundle) throws IOException {
        boolean archive = !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
        if (archive) require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip"), "Expected a pack directory or ZIP file");
        try (ZipFile zip = archive ? new ZipFile(path.toFile()) : null) {
            String text;
            if (zip == null) {
                Path meta = path.resolve("pack.mcmeta");
                require(Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS), "Missing pack.mcmeta at the pack root");
                text = Files.readString(meta);
            } else {
                ZipEntry entry = zip.getEntry("pack.mcmeta");
                require(entry != null && !entry.isDirectory(), "Missing pack.mcmeta at the ZIP root");
                try (InputStream input = zip.getInputStream(entry)) {
                    text = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            var meta = metadata(text);
            var selected = roots(meta, kind, version, bundle);
            var effective = new LinkedHashMap<String, String>();
            if (zip == null) {
                for (String root : selected) scanDirectory(path, root, effective);
            } else {
                var files = zip.stream().sorted(Comparator.comparing(ZipEntry::getName)).toList();
                var seen = new HashSet<String>();
                for (ZipEntry entry : files) {
                    String name = entry.getName();
                    if (entry.isDirectory()) name = name.substring(0, name.length() - 1);
                    require(relativePath(name), "Invalid ZIP entry: " + entry.getName());
                    require(seen.add(name), "Duplicate ZIP entry: " + name);
                }
                for (String root : selected) for (ZipEntry entry : files) {
                    String name = entry.getName();
                    if (!entry.isDirectory() && name.startsWith(root + "/"))
                        effective.put(name.substring(root.length() + 1), name);
                }
            }
            return new Pack(path, kind, archive, Collections.unmodifiableMap(effective));
        }
    }

    private static void scanDirectory(Path pack, String name, Map<String, String> effective) throws IOException {
        Path root = pack.resolve(name);
        for (Path part = root; !part.equals(pack); part = part.getParent())
            require(!Files.isSymbolicLink(part), "Symbolic link in pack: " + part);
        if (!Files.exists(root)) return;
        require(Files.isDirectory(root), "Expected a resource directory: " + root);
        try (var stream = Files.walk(root)) {
            for (Path file : stream.sorted().toList()) {
                require(!Files.isSymbolicLink(file), "Symbolic link in pack: " + file);
                if (Files.isDirectory(file)) continue;
                require(Files.isRegularFile(file), "Unsupported resource file: " + file);
                String relative = root.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
                require(relativePath(relative), "Invalid resource path: " + relative);
                effective.put(relative, name + "/" + relative);
            }
        }
    }

    private static Map<?, ?> metadata(String text) {
        try {
            return object(PackResources.metadataJson(text), "pack.mcmeta");
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Invalid JSON in pack.mcmeta" +
                    (failure.getMessage() == null ? "" : ": " + failure.getMessage()), failure);
        }
    }

    private static List<String> roots(Map<?, ?> meta, Kind kind, String version, boolean bundle) {
        var pack = object(meta.get("pack"), "pack.mcmeta pack");
        PackFormat target = PackFormat.forVersion(version, kind.assets());
        boolean modern = PackFormat.modern(version);
        boolean overlays = PackFormat.overlays(version);
        var range = modern ? modernRange(pack) :
                legacyRange(overlays && pack.containsKey("supported_formats") ? pack.get("supported_formats") : pack.get("pack_format"));
        require(range.contains(target), "pack.mcmeta does not support " + kind.configName + " format " + target + " for Minecraft " + version);
        if (bundle) {
            require(!nonEmpty(meta, "filter", "block"), "pack.mcmeta uses filter.block; set bundle = false");
            require(!nonEmpty(meta, "features", "enabled"), "pack.mcmeta uses features.enabled; set bundle = false");
        }
        var roots = new ArrayList<String>();
        roots.add(kind.directory);
        if (!overlays || !meta.containsKey("overlays")) return roots;
        var entries = array(object(meta.get("overlays"), "overlays").get("entries"), "overlays.entries");
        for (Object entry : entries) {
            var fields = object(entry, "overlays entry");
            String directory = string(fields.get("directory"), "overlays.directory");
            require(relativePath(directory) && !directory.contains("/"), "Invalid overlay directory: " + directory);
            var overlay = modern ? modernRange(fields) : legacyRange(fields.get("formats"));
            if (overlay.contains(target)) roots.add(directory + "/" + kind.directory);
        }
        return roots;
    }

    private static boolean nonEmpty(Map<?, ?> meta, String section, String property) {
        if (!meta.containsKey(section)) return false;
        return !array(object(meta.get(section), section).get(property), section + "." + property).isEmpty();
    }

    private record Range(PackFormat min, PackFormat max) {
        Range { require(min.compareTo(max) <= 0, "Invalid pack format range: " + min + " to " + max); }
        boolean contains(PackFormat target) { return min.compareTo(target) <= 0 && max.compareTo(target) >= 0; }
    }

    private static Range modernRange(Map<?, ?> fields) {
        return new Range(endpoint(fields.get("min_format"), 0), endpoint(fields.get("max_format"), Integer.MAX_VALUE));
    }

    private static PackFormat endpoint(Object value, int defaultMinor) {
        if (value instanceof List<?> pair) {
            require(pair.size() == 1 || pair.size() == 2, "Expected a pack format pair");
            return new PackFormat(integer(pair.getFirst()), pair.size() == 2 ? integer(pair.get(1)) : defaultMinor);
        }
        return new PackFormat(integer(value), defaultMinor);
    }

    private static Range legacyRange(Object value) {
        Object low = value, high = value;
        if (value instanceof List<?> pair) {
            require(pair.size() == 2, "Expected two format bounds");
            low = pair.getFirst();
            high = pair.getLast();
        } else if (value instanceof Map<?, ?> fields) {
            low = fields.get("min_inclusive");
            high = fields.get("max_inclusive");
        }
        return new Range(new PackFormat(integer(low), 0), new PackFormat(integer(high), Integer.MAX_VALUE));
    }

    private static int integer(Object value) {
        if (value instanceof BigDecimal number) {
            try {
                int result = number.intValueExact();
                if (result >= 0) return result;
            } catch (ArithmeticException ignored) { }
        }
        throw new IllegalArgumentException("Expected a nonnegative pack format integer, got " + value);
    }

    private static boolean relativePath(String path) {
        if (path.indexOf('\\') >= 0 || path.chars().anyMatch(c -> c < 32 || "<>:\"|?*".indexOf(c) >= 0)) return false;
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || part.endsWith(".") || part.endsWith(" ")) return false;
        }
        return true;
    }

    private static String string(Object value, String label) {
        if (value instanceof String text && !text.isBlank()) return text;
        throw new IllegalArgumentException(label + " must be a nonempty string");
    }

    private static Map<?, ?> object(Object value, String label) {
        if (value instanceof Map<?, ?> fields) return fields;
        throw new IllegalArgumentException(label + " must be an object");
    }

    private static List<?> array(Object value, String label) {
        if (value instanceof List<?> list) return list;
        throw new IllegalArgumentException(label + " must be an array");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    private static String digest(Path path) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var stream = new DigestInputStream(Files.newInputStream(path), digest)) {
                stream.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void writeCached(Path target, InputStream input) throws IOException {
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), ".resource-", ".tmp");
        try {
            Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
