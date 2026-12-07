package top.mcfpp.api.resources;

import java.util.regex.Pattern;

/** Lexical rules for literal Minecraft command arguments. Filesystem and command-specific limits apply separately. */
public final class MinecraftNames {
    private MinecraftNames() {}

    private static final String NAMESPACE = "[a-z0-9_.-]+";
    private static final String PATH = "[a-z0-9_./-]+";
    static final String QUALIFIED_RESOURCE = NAMESPACE + ":" + PATH;
    private static final Pattern RESOURCE_ID = Pattern.compile(QUALIFIED_RESOURCE);
    private static final Pattern RESOURCE_PATH = Pattern.compile(PATH);
    private static final Pattern RESOURCE_NAMESPACE = Pattern.compile(NAMESPACE);
    private static final Pattern SIMPLE_NAME = Pattern.compile("[A-Za-z0-9_.+-]+");
    private static final Pattern BLOCK_STATE_PART = Pattern.compile("[a-z0-9_]+");

    public static boolean isNamespace(String text) { return RESOURCE_NAMESPACE.matcher(text).matches(); }
    public static boolean isQualifiedResource(String text) { return RESOURCE_ID.matcher(text).matches(); }
    public static boolean isResource(String text) {
        return text.indexOf(':') < 0 ? RESOURCE_PATH.matcher(text).matches() : isQualifiedResource(text);
    }
    public static boolean isSimpleName(String text) { return SIMPLE_NAME.matcher(text).matches(); }
    public static boolean isBlockStatePart(String text) { return BLOCK_STATE_PART.matcher(text).matches(); }
}
