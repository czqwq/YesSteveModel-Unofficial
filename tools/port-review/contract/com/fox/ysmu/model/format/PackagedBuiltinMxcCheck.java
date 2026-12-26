package com.fox.ysmu.model.format;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.fox.ysmu.model.resource.mxc.MxcContainer;
import com.fox.ysmu.util.Md5Utils;

/** BuiltinModelIndexTool.java:220-235. Reopen each converted candidate from the distribution. */
public final class PackagedBuiltinMxcCheck {

    public static final Class<?> READER = BuiltinMxc.class;

    private PackagedBuiltinMxcCheck() {}

    public static int verify(ZipFile zip) throws IOException {
        int count = 0;
        int avatars = 0;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            String path = "/" + entry.getName();
            if (path.startsWith(BuiltinAvatar.ROOT)) {
                if (entry.getSize() <= BuiltinAvatar.HEADER || entry.getSize() > BuiltinAvatar.LIMIT)
                    throw new IOException("Invalid builtin avatar size " + path);
                byte[] key = new byte[BuiltinMxc.DIGEST_LENGTH];
                byte[] bytes = new byte[(int) entry.getSize()];
                try (DataInputStream stream = new DataInputStream(open(zip, path))) {
                    stream.readFully(bytes);
                }
                System.arraycopy(bytes, 0, key, 0, key.length);
                if (!path.equals(BuiltinAvatar.ROOT + Md5Utils.toHexString(key))
                    || BuiltinAvatar.decode(key, bytes) == null)
                    throw new IOException("Invalid packaged AVIF samples " + path);
                avatars++;
                continue;
            }
            if (path.endsWith(".class")
                && (path.endsWith("/BuiltinMxcTool.class") || path.contains("/BuiltinMxcTool$")))
                throw new IOException("Build tool in release JAR " + path);
            if (!path.startsWith(BuiltinMxc.ROOT) || path.startsWith(BuiltinMxc.ROOT + "chunks/")) continue;
            String key = path.substring(BuiltinMxc.ROOT.length());
            if (!key.matches("[0-9a-f]{64}") || entry.getSize() <= 0)
                throw new IOException("Invalid builtin MXC receipt " + path);
            try {
                BuiltinMxc packed = BuiltinMxc.read(key, name -> open(zip, name));
                if (packed == null || !packed.revision().matches("[0-9a-f]{32}"))
                    throw new IOException("Missing builtin MXC or invalid source revision");
                MxcContainer container = new MxcContainer(packed.bytes());
                if (!container.currentSchema() || container.expectedInlineFileSize() != packed.bytes().length
                    || !container.fileDigest().equals(packed.fileDigest())
                    || !container.modelId().equals(packed.modelId()))
                    throw new IOException("Converted MXC does not match receipt for " + packed.modelId());
            } catch (IOException failure) {
                throw new IOException("Cannot verify builtin MXC " + path, failure);
            }
            count++;
        }
        if (avatars == 0) throw new IOException("Missing packaged AVIF samples");
        System.out.println("Verified " + avatars + " packaged AVIF sample sets");
        return count;
    }

    // Keep every lookup in the same archive, including shared images, sound data and chunks.
    private static InputStream open(ZipFile zip, String path) throws IOException {
        ZipEntry entry = zip.getEntry(path.substring(1));
        if (entry == null || entry.isDirectory() || entry.getSize() <= 0)
            throw new IOException("Missing or empty builtin MXC resource " + path);
        return zip.getInputStream(entry);
    }
}
