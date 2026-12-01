package dev.photosync.app.core;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.regex.Pattern;

/** Sync paths are relative names, not filesystem instructions.
 * Android/Linux can preserve ordinary names ending in spaces or dots exactly. */
public final class SafePaths {
    private SafePaths() {}
    private static final Pattern RESERVED = Pattern.compile(
            "(?i)(CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9\\u00b9\\u00b2\\u00b3]|LPT[1-9\\u00b9\\u00b2\\u00b3])");

    public static String segment(String name) {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.replaceAll("[ .]+$", "").isEmpty())
            throw invalid(name);
        // A trailing space/dot is not traversal on Android's Linux filesystem.
        // On Windows it can alias a different path, so keep rejecting it there.
        if (File.separatorChar == '\\' && (name.endsWith(".") || name.endsWith(" ")))
            throw new IllegalArgumentException("Windows cannot safely preserve this filename: [" + name + "]");
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 32 || c == 127 || "/\\:*?\"<>|".indexOf(c) >= 0) throw invalid(name);
        }
        String stem = name.split("\\.", 2)[0].trim();
        if (RESERVED.matcher(stem).matches()) throw invalid(name);
        return name;
    }

    private static IllegalArgumentException invalid(String name) {
        return new IllegalArgumentException("Invalid or non-portable sync filename: "
                + "[" + String.valueOf(name).replaceAll("\\p{Cntrl}", "?") + "]");
    }

    public static String relative(String path) {
        if (path == null || path.isEmpty()) throw invalid(path);
        for (String part : path.split("/", -1)) {
            try { segment(part); }
            catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Unsafe sync path [" + path + "]: " + e.getMessage(), e);
            }
        }
        return path;
    }

    /** Validate a provider's single filename BEFORE joining it to its parent. */
    public static String child(String parent, String name) {
        try { segment(name); }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsafe filename under [" + parent + "]: " + e.getMessage(), e);
        }
        return parent.isEmpty() ? name : parent + "/" + name;
    }

    /** The configured root is trusted; no symlink or redirected component below it is allowed.
     *  Nonexistent components are allowed so a download can create new folders.
     *  This is a pre-operation check, not an OS-level lock against concurrent path changes. */
    public static File resolve(File root, String rel) {
        relative(rel);
        try {
            File base = root.getCanonicalFile(), current = base;
            for (String part : rel.split("/")) {
                current = new File(current, part);
                try {
                    BasicFileAttributes attrs = Files.readAttributes(current.toPath(), BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS);
                    if (attrs.isSymbolicLink() || !current.getCanonicalFile().equals(current.getAbsoluteFile()))
                        throw new IOException("Redirected sync path: " + rel);
                } catch (NoSuchFileException ignored) {
                    // A missing component is safe to create, if no parent is redirected.
                }
            }
            if (!current.getCanonicalFile().toPath().startsWith(base.toPath()))
                throw new IOException("Sync path escapes its folder: " + rel);
            return current;
        } catch (IOException e) {
            throw new IllegalArgumentException("Unsafe sync path: " + rel, e);
        }
    }
}
