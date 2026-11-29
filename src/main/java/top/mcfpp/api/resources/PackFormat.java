package top.mcfpp.api.resources;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Data and asset formats for the Minecraft releases supported by the compiler. */
public record PackFormat(int major, int minor) implements Comparable<PackFormat> {
    private record Target(PackFormat data, PackFormat assets, boolean overlays, boolean modern) {}
    private static final Map<String, Target> TARGETS = targets();

    private static Map<String, Target> targets() {
        var values = new LinkedHashMap<String, Target>();
        legacy(values, 81, 64, "1.21.7", "1.21.8");
        legacy(values, 80, 63, "1.21.6");
        legacy(values, 71, 55, "1.21.5");
        legacy(values, 61, 46, "1.21.4");
        legacy(values, 57, 42, "1.21.3", "1.21.2");
        legacy(values, 48, 34, "1.21.1", "1.21");
        legacy(values, 41, 32, "1.20.6", "1.20.5");
        legacy(values, 26, 22, "1.20.4", "1.20.3");
        legacy(values, 18, 18, "1.20.2");
        legacy(values, 15, 15, "1.20.1", "1.20");
        legacy(values, 12, 13, "1.19.4");
        legacy(values, 10, 12, "1.19.3");
        legacy(values, 10, 9, "1.19.2", "1.19.1", "1.19");
        legacy(values, 9, 8, "1.18.2");
        legacy(values, 8, 8, "1.18.1", "1.18");
        legacy(values, 7, 7, "1.17.1", "1.17");
        legacy(values, 6, 6, "1.16.5", "1.16.4", "1.16.3", "1.16.2");
        legacy(values, 5, 5, "1.16.1", "1.16", "1.15.2", "1.15.1", "1.15");
        legacy(values, 4, 4, "1.14.4", "1.14.3", "1.14.2", "1.14.1", "1.14", "1.13.2", "1.13.1", "1.13");
        values.put("26.1", new Target(new PackFormat(101, 1), new PackFormat(84, 0), true, true));
        values.put("26.2", new Target(new PackFormat(107, 1), new PackFormat(88, 0), true, true));
        values.put("26.3", new Target(new PackFormat(121, 0), new PackFormat(97, 1), true, true));
        return java.util.Collections.unmodifiableMap(values);
    }

    private static void legacy(Map<String, Target> values, int data, int assets, String... versions) {
        var target = new Target(new PackFormat(data, 0), new PackFormat(assets, 0), data >= 18, false);
        for (String version : versions) values.put(version, target);
    }

    public static java.util.Set<String> versions() { return TARGETS.keySet(); }

    private static Target target(String version) {
        var target = TARGETS.get(version);
        if (target == null) throw new IllegalArgumentException("Unsupported version: " + version);
        return target;
    }

    public static PackFormat forVersion(String version, boolean assets) {
        var target = target(version);
        return assets ? target.assets : target.data;
    }

    public static boolean overlays(String version) { return target(version).overlays; }
    public static boolean modern(String version) { return target(version).modern; }
    public List<Integer> pair() { return List.of(major, minor); }

    @Override public int compareTo(PackFormat other) {
        int order = Integer.compare(major, other.major);
        return order != 0 ? order : Integer.compare(minor, other.minor);
    }

    @Override public String toString() { return major + "." + minor; }
}
