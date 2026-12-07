package top.mcfpp.api.resources;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Immutable registry and datapack resource IDs extracted from one Minecraft Java Edition version. */
public final class VanillaResources {
    private static final Pattern VERSION = Pattern.compile("[0-9]+\\.[0-9]+(?:\\.[0-9]+)?");
    private static final VanillaResources EMPTY = new VanillaResources(Map.of());

    private final Map<String, List<String>> kinds;

    private VanillaResources(Map<String, List<String>> kinds) {
        this.kinds = Map.copyOf(kinds);
    }

    /** Loads the bundled snapshot for an exact target version. Missing snapshots contain no known kinds. */
    public static VanillaResources forVersion(String version) {
        if (!VERSION.matcher(version).matches()) return EMPTY;
        String path = "/minecraft-registries/" + version + ".tsv";
        var input = VanillaResources.class.getResourceAsStream(path);
        if (input == null) return EMPTY;
        try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            var kinds = new HashMap<String, List<String>>();
            for (String line; (line = reader.readLine()) != null;) {
                if (line.isBlank() || line.startsWith("#")) continue;
                int separator = line.indexOf('\t');
                if (separator < 1) throw new IOException("Invalid resource catalog row in " + path);
                String kind = PackResources.resourceKind(line.substring(0, separator));
                var ids = line.substring(separator + 1);
                var sorted = ids.equals("-") ? List.<String>of() : Arrays.stream(ids.split(" ")).distinct().sorted().toList();
                if (kinds.put(kind, sorted) != null) throw new IOException("Duplicate resource catalog kind " + kind);
            }
            return new VanillaResources(kinds);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot read bundled resource catalog " + path, failure);
        }
    }

    /** Lists the built-in IDs for one kind. */
    public List<String> ids(String kind) {
        return kinds.getOrDefault(PackResources.resourceKind(kind), List.of());
    }

    /** Lists the kinds described by this target version's resource catalog. */
    public Set<String> kinds() {
        return kinds.keySet();
    }

    /** Convenience lookup for callers that do not retain an index for the target version. */
    public static List<String> ids(String version, String kind) {
        return forVersion(version).ids(kind);
    }

    /** True when the snapshot describes the kind, including kinds with an empty ID list. */
    public boolean knows(String kind) {
        return kinds.containsKey(PackResources.resourceKind(kind));
    }

    public boolean contains(PackResources.Key key) {
        return Collections.binarySearch(ids(key.kind()), key.id()) >= 0;
    }
}
