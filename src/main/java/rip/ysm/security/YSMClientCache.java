package rip.ysm.security;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import com.fox.ysmu.ysmu;

import rip.ysm.algorithms.CityHash;
import rip.ysm.algorithms.MT19937;

public class YSMClientCache {

    /** Keep a malformed/stale cache entry from reaching Files.readAllBytes and exhausting the client heap. */
    private static final long MAX_CACHE_FILE_BYTES = 64L * 1024L * 1024L;
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    public static String generateCacheFileName(long hash1, long hash2, byte[] rtKey) {
        if (rtKey == null || rtKey.length != 56) return null;
        // S-04（记录级）：该 seed 与参考实现逐字节相同，源码注释 "todo: 换成真随机数" 也是上游原文。
        // 缓存文件名因此可预测，但内容仍由 CityHash 签名 + verifyFileContent 校验，不构成安全缺陷；
        // 这里保持与参考一致（换 seed 会让已有客户端缓存全部失效），只在审计记录里登记。
        int seed = 114514;

        MT19937 mt = new MT19937(Integer.toUnsignedLong(seed));
        long m1 = hash1 ^ mt.extract_number();
        long m2 = hash2 ^ mt.extract_number();

        ByteBuffer buf = ByteBuffer.allocate(20)
            .order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(seed);
        buf.putLong(m1);
        buf.putLong(m2);
        byte[] bufArray = buf.array();

        for (int i = 0; i < bufArray.length; i++) {
            bufArray[i] ^= rtKey[i % rtKey.length];
        }

        char[] name = new char[bufArray.length * 2];
        int index = 0;
        for (byte b : bufArray) {
            int value = b & 0xFF;
            name[index++] = HEX_DIGITS[value >>> 4];
            name[index++] = HEX_DIGITS[value & 0x0F];
        }
        return new String(name);
    }

    public static boolean verifyFileContent(File cacheFile, long hash1, long hash2) {
        return readVerifiedFileContent(cacheFile, hash1, hash2) != null;
    }

    /**
     * Reads and verifies a cache entry in one pass. The old join path verified a hit by reading and hashing the
     * complete encrypted file, then read the same file again before decrypting it. For multi-megabyte model payloads
     * that doubled disk IO and page-cache pressure for every cached model. The async OpenYSM loader uses this method
     * so the verified bytes are handed directly to the decryptor.
     */
    public static byte[] readVerifiedFileContent(File cacheFile, long hash1, long hash2) {
        if (cacheFile == null || !Files.isRegularFile(cacheFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }

        // RemoteModelStore.java:695-718. Take the size and the verified bytes from the same open file.
        try (var input = Files.newByteChannel(cacheFile.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long fileLength = input.size();
            if (fileLength <= 8 || fileLength > MAX_CACHE_FILE_BYTES) return null;
            byte[] fileData = new byte[(int) fileLength];
            var bytes = ByteBuffer.wrap(fileData);
            while (bytes.hasRemaining()) {
                if (Thread.currentThread()
                    .isInterrupted() || input.read(bytes) <= 0) return null;
            }
            if (input.size() != fileLength) return null;
            int payloadLen = fileData.length - 8;

            long realHash = ByteBuffer.wrap(fileData, payloadLen, 8)
                .order(ByteOrder.LITTLE_ENDIAN)
                .getLong();

            CityHash ch = new CityHash();
            long calculatedHash = ch.hash64WithSeed(fileData, 0, payloadLen, YsmCrypt.SEED_CACHE_VERIFICATION);

            long verif = calculatedHash ^ hash1 ^ hash2;
            return verif == realHash ? fileData : null;
        } catch (Exception e) {
            // M-16：旧实现静默 return false（“文件不可读”与“签名不符”无法区分，latest.log 里查不到线索）。
            // 返回语义不变，只补一条日志。
            ysmu.LOG.warn("Failed to verify YSM client cache file {}", cacheFile, e);
            return null;
        }
    }

    public static UUID getModelUUIDFromFileName(String fileName, byte[] rtKey) {
        if (fileName == null || fileName.length() != 40 || rtKey == null || rtKey.length != 56) {
            return null;
        }

        try {
            byte[] buf = new byte[20];
            for (int i = 0; i < 20; i++) {
                int high = Character.digit(fileName.charAt(i * 2), 16);
                int low = Character.digit(fileName.charAt(i * 2 + 1), 16);
                if (high == -1 || low == -1) return null;
                buf[i] = (byte) ((high << 4) | low);
            }

            for (int i = 0; i < buf.length; i++) {
                buf[i] ^= rtKey[i % rtKey.length];
            }

            ByteBuffer byteBuf = ByteBuffer.wrap(buf)
                .order(ByteOrder.LITTLE_ENDIAN);
            int seed = byteBuf.getInt();
            long m1 = byteBuf.getLong();
            long m2 = byteBuf.getLong();

            MT19937 mt = new MT19937(Integer.toUnsignedLong(seed));
            long hash1 = m1 ^ mt.extract_number();
            long hash2 = m2 ^ mt.extract_number();

            return new UUID(hash1, hash2);
        } catch (Exception e) {
            return null;
        }
    }

    public static Map<UUID, File> buildCacheIndex(File cacheDir, byte[] rtKey) {
        Map<UUID, File> cacheIndex = new HashMap<>();

        if (!cacheDir.exists() || !cacheDir.isDirectory()) {
            return cacheIndex;
        }

        File[] files = cacheDir.listFiles();
        if (files == null) return cacheIndex;

        for (File file : files) {
            if (file.isFile()) {
                UUID realModelUuid = getModelUUIDFromFileName(file.getName(), rtKey);
                if (realModelUuid != null) {
                    cacheIndex.put(realModelUuid, file);
                }
            }
        }
        return cacheIndex;
    }
}
