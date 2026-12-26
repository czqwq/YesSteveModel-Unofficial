package rip.ysm.algorithms;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Objects;

import com.fox.ysmu.nativebridge.NativeCodecs;

import rip.ysm.zstd.ZstdUtil;

public class YsmZstd {

    /**
     * 解压 YSM 魔改过的 zstd 帧。
     *
     * 内部的 {@code wash(...)} 会**就地改写**传入的数据（清除 FHD 的 checksum 位、把魔改块头还原成标准块头），
     * 旧实现直接把调用方数组交出去，任何复用该数组的调用点都会拿到被改写的数据。这里先克隆一份，保证入参
     * 零副作用；解压输出与旧实现逐字节相同（洗白逻辑未变，只是作用在副本上）。{@code null} 仍按原语义交给
     * {@code wash} 抛 {@link IllegalArgumentException}。
     */
    public static byte[] decompress(byte[] rawData) throws IOException {
        return decompress(rawData, Long.MAX_VALUE);
    }

    /**
     * 与 {@link #decompress(byte[])} 相同，但给解压输出设上限（phase55：上传校验的防解压炸弹手段）。
     * 默认路径（模型缓存/磁盘模型读取）仍用无限上限，只有网络上传的校验走这里。
     */
    public static byte[] decompress(byte[] rawData, long maxOutputBytes) throws IOException {
        // 公共入口默认假设调用方可能复用入参，所以先克隆；wash 仍需就地改写。
        return decompressOwned(rawData == null ? null : rawData.clone(), maxOutputBytes);
    }

    /**
     * 评审 12：调用方保证 {@code rawData} 是独占的、不会再被读取时使用。{@link #wash(byte[])} 会就地改写
     * 块头，这里省掉 {@link #decompress(byte[], long)} 的整份克隆。只允许传刚解密/刚切出的私有数组。
     */
    public static byte[] decompressOwned(byte[] rawData, long maxOutputBytes) throws IOException {
        byte[] data = YsmZstd.wash(rawData);
        // The native layer is a standard-zstd codec; `wash` above has already turned the YSM frame into
        // one, so it can take the same bytes. It declines (null) frames with no declared content size and
        // when the layer is unavailable, which is exactly when the Java streaming path below is needed.
        int nativeLimit = maxOutputBytes >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(0, maxOutputBytes);
        byte[] accelerated = NativeCodecs.zstdDecompress(data, nativeLimit);
        if (accelerated != null) {
            return accelerated;
        }
        return ZstdUtil.decompress(data, maxOutputBytes);
    }

    public static byte[] compress(byte[] rawData) {
        byte[] zstdData = NativeCodecs.zstdCompress(rawData, 3);
        if (zstdData == null) {
            zstdData = ZstdUtil.compress(rawData, 3);
        }
        return YsmZstd.obfuscate(zstdData);
    }

    /** Use just the readable part of a borrowed buffer. Older codecs still get an exact-length array. */
    public static byte[] compress(byte[] rawData, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, rawData.length);
        if (length == rawData.length) return compress(rawData);
        byte[] frame = NativeCodecs.zstdCompressRange(rawData, offset, length, 3);
        if (frame != null) return obfuscate(frame);
        return compress(Arrays.copyOfRange(rawData, offset, offset + length));
    }

    private static byte[] wash(byte[] data) {
        if (data == null || data.length < 5) {
            throw new IllegalArgumentException("Invalid data length");
        }

        ByteBuffer buffer = ByteBuffer.wrap(data)
            .order(ByteOrder.LITTLE_ENDIAN);

        int magic = buffer.getInt(0);
        if (magic != 0xFD2FB528) {
            throw new IllegalArgumentException("Not a standard ZSTD Magic Number. May be skippable frame or unknown.");
        }

        byte fhd = data[4];
        data[4] = (byte) (fhd & 0xFB);

        int frameHeaderSize = calculateFrameHeaderSize(fhd);
        int offset = 4 + frameHeaderSize;

        while (offset + 3 <= data.length) {
            int b0 = data[offset] & 0xFF;
            int b1 = data[offset + 1] & 0xFF;
            int b2 = data[offset + 2] & 0xFF;
            int cBlockHeader = b0 | (b1 << 8) | (b2 << 16);
            int lastBlock = (b0 >> 7) & 1;
            int blockTypeYSM = (b0 >> 5) & 3;

            int rawSize = ((b0 & 0x1F) << 16) | b1 | (b2 << 8);
            int cSize = rawSize ^ 0xD4E9;
            int blockTypeStd;
            switch (blockTypeYSM) {
                case 0:
                    blockTypeStd = 2;
                    break;
                case 1:
                    blockTypeStd = 1;
                    break;
                case 2:
                    blockTypeStd = 3;
                    break;
                case 3:
                    blockTypeStd = 0;
                    break;
                default:
                    throw new IllegalStateException("Unknown block type");
            }

            int stdHeader = lastBlock | (blockTypeStd << 1) | (cSize << 3);

            data[offset] = (byte) (stdHeader & 0xFF);
            data[offset + 1] = (byte) ((stdHeader >> 8) & 0xFF);
            data[offset + 2] = (byte) ((stdHeader >> 16) & 0xFF);

            int blockDataSize = (blockTypeStd == 1) ? 1 : cSize;
            offset += 3 + blockDataSize;

            if (lastBlock == 1) {
                break;
            }
        }
        return data;
    }

    private static byte[] obfuscate(byte[] data) {
        if (data == null || data.length < 5) {
            throw new IllegalArgumentException("Invalid data length");
        }

        ByteBuffer buffer = ByteBuffer.wrap(data)
            .order(ByteOrder.LITTLE_ENDIAN);
        int magic = buffer.getInt(0);
        if (magic != 0xFD2FB528) {
            throw new IllegalArgumentException("Not a standard ZSTD frame.");
        }

        byte fhd = data[4];
        int frameHeaderSize = calculateFrameHeaderSize(fhd);
        int offset = 4 + frameHeaderSize;

        while (offset + 3 <= data.length) {
            int b0 = data[offset] & 0xFF;
            int b1 = data[offset + 1] & 0xFF;
            int b2 = data[offset + 2] & 0xFF;
            int cBlockHeader = b0 | (b1 << 8) | (b2 << 16);

            int lastBlock = cBlockHeader & 1;
            int blockTypeStd = (cBlockHeader >> 1) & 3;
            int cSize = cBlockHeader >> 3;

            int blockDataSize = (blockTypeStd == 1) ? 1 : cSize;

            int blockTypeYSM;
            switch (blockTypeStd) {
                case 0:
                    blockTypeYSM = 3;
                    break;
                case 1:
                    blockTypeYSM = 1;
                    break;
                case 2:
                    blockTypeYSM = 0;
                    break;
                case 3:
                    blockTypeYSM = 2;
                    break;
                default:
                    throw new IllegalStateException("Unknown block type");
            }

            int rawSize = cSize ^ 0xD4E9;
            int ysmB0 = (lastBlock << 7) | (blockTypeYSM << 5) | ((rawSize >> 16) & 0x1F);
            int ysmB1 = rawSize & 0xFF;
            int ysmB2 = (rawSize >> 8) & 0xFF;

            data[offset] = (byte) ysmB0;
            data[offset + 1] = (byte) ysmB1;
            data[offset + 2] = (byte) ysmB2;

            offset += 3 + blockDataSize;

            if (lastBlock == 1) {
                break;
            }
        }

        return data;
    }

    private static int calculateFrameHeaderSize(byte fhd) {
        int size = 1;
        int fcsFieldSize = fhd & 3;
        boolean singleSegment = ((fhd >> 5) & 1) == 1;
        int dictIdFlag = (fhd >> 0) & 3;

        int dictIdSize = 0;
        int dictIdBits = fhd & 3;
        if (dictIdBits == 1) dictIdSize = 1;
        else if (dictIdBits == 2) dictIdSize = 2;
        else if (dictIdBits == 3) dictIdSize = 4;

        int fcsSize = 0;
        int fcsBits = (fhd >> 6) & 3;
        if (fcsBits == 0) fcsSize = singleSegment ? 1 : 0;
        else if (fcsBits == 1) fcsSize = 2;
        else if (fcsBits == 2) fcsSize = 4;
        else if (fcsBits == 3) fcsSize = 8;

        int windowDescSize = singleSegment ? 0 : 1;

        return size + windowDescSize + dictIdSize + fcsSize;
    }
}
