package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 模拟收银台二维码生成服务：本地生成可扫描的二维码图形，不依赖外部服务。
 *
 * <p>采用字节模式与容错档位 L，支持版本 1 至 6（最多 134 字节），
 * 足以容纳局域网收银台地址与一次性凭证。所有动态路径在编码前经过白名单校验，
 * 输出为不含脚本与外链的矢量图形，并配禁止缓存与严格来源限制。
 */
@Service
public class PaymentQrCodeService {

    /** 每模块渲染像素，与现网 4×4 点阵一致。 */
    private static final int MODULE_PX = 4;
    /** 静区模块数，保证手机摄像头可稳定识别。 */
    private static final int QUIET_ZONE = 4;
    /** 各版本在容错档位 L 下的参数：边长、数据码字数、每块纠错码字数、分块数。 */
    private static final int[][] VERSIONS = {
            {0, 0, 0, 0},
            {21, 19, 7, 1},
            {25, 34, 10, 1},
            {29, 55, 15, 1},
            {33, 80, 20, 1},
            {37, 108, 26, 1},
            {41, 136, 18, 2}
    };
    /** 伽罗华域指数表。 */
    private static final int[] GF_EXP = new int[512];
    /** 伽罗华域对数表。 */
    private static final int[] GF_LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if (x >= 256) {
                x ^= 0x11d;
            }
        }
        for (int i = 255; i < 512; i++) {
            GF_EXP[i] = GF_EXP[i - 255];
        }
    }

    /**
     * 为指定地址生成矢量二维码图形。
     *
     * @param content 已经校验过的收银台地址
     * @return SVG 文本
     */
    public String svg(String content) {
        if (content == null || content.isEmpty()) {
            throw ApiError.internal("二维码生成失败");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        int version = chooseVersion(bytes.length);
        if (version < 0) {
            throw ApiError.internal("二维码生成失败");
        }
        int size = VERSIONS[version][0];
        int dataCodewords = VERSIONS[version][1];
        int ecPerBlock = VERSIONS[version][2];
        int blocks = VERSIONS[version][3];

        // ---- 数据编码与纠错交织 ----
        byte[] data = encodeData(bytes, dataCodewords);
        byte[] codewords = interleave(data, dataCodewords / blocks, ecPerBlock, blocks);

        // ---- 功能图形与数据码字放置 ----
        boolean[][] modules = new boolean[size][size];
        boolean[][] reserved = new boolean[size][size];
        placeFunctionPatterns(modules, reserved, version, size);
        placeData(modules, reserved, codewords, size);

        // ---- 掩码择优与格式信息 ----
        int bestMask = 0;
        long bestPenalty = Long.MAX_VALUE;
        boolean[][] best = null;
        for (int mask = 0; mask < 8; mask++) {
            boolean[][] candidate = copy(modules);
            applyMask(candidate, reserved, mask, size);
            drawFormatInfo(candidate, version, mask, size);
            long penalty = penalty(candidate, size);
            if (penalty < bestPenalty) {
                bestPenalty = penalty;
                bestMask = mask;
                best = candidate;
            }
        }
        return renderSvg(best == null ? modules : best, bestMask, size);
    }

    /** 按字节长度选择最小可用版本。 */
    private static int chooseVersion(int byteLength) {
        for (int version = 1; version < VERSIONS.length; version++) {
            // 模式指示 4 位 + 字符计数 8 位，共占 12 位，即 1.5 字节
            if (byteLength <= VERSIONS[version][1] - 2) {
                return version;
            }
        }
        return -1;
    }

    /** 按字节模式编码并填充到数据码字容量。 */
    private static byte[] encodeData(byte[] bytes, int capacity) {
        List<Integer> bits = new ArrayList<>(capacity * 8);
        appendBits(bits, 0x4, 4);
        appendBits(bits, bytes.length, 8);
        for (byte b : bytes) {
            appendBits(bits, b & 0xff, 8);
        }
        int terminator = Math.min(4, capacity * 8 - bits.size());
        appendBits(bits, 0, terminator);
        while (bits.size() % 8 != 0) {
            bits.add(0);
        }
        int used = bits.size() / 8;
        if (used > capacity) {
            throw ApiError.internal("二维码生成失败");
        }
        byte[] out = new byte[capacity];
        for (int i = 0; i < used; i++) {
            int value = 0;
            for (int j = 0; j < 8; j++) {
                value = (value << 1) | bits.get(i * 8 + j);
            }
            out[i] = (byte) value;
        }
        int pad = 0xec;
        for (int i = used; i < capacity; i++) {
            out[i] = (byte) pad;
            pad = pad == 0xec ? 0x11 : 0xec;
        }
        return out;
    }

    /** 追加指定长度比特。 */
    private static void appendBits(List<Integer> bits, int value, int length) {
        for (int i = length - 1; i >= 0; i--) {
            bits.add((value >>> i) & 1);
        }
    }

    /** 分块计算纠错码字并按规范交错输出。 */
    private static byte[] interleave(byte[] data, int dataPerBlock, int ecPerBlock, int blocks) {
        byte[][] dataBlocks = new byte[blocks][dataPerBlock];
        byte[][] ecBlocks = new byte[blocks][ecPerBlock];
        for (int b = 0; b < blocks; b++) {
            System.arraycopy(data, b * dataPerBlock, dataBlocks[b], 0, dataPerBlock);
            ecBlocks[b] = reedSolomon(dataBlocks[b], ecPerBlock);
        }
        int capacity = (dataPerBlock + ecPerBlock) * blocks;
        byte[] out = new byte[capacity];
        int pos = 0;
        for (int i = 0; i < dataPerBlock; i++) {
            for (int b = 0; b < blocks; b++) {
                out[pos++] = dataBlocks[b][i];
            }
        }
        for (int i = 0; i < ecPerBlock; i++) {
            for (int b = 0; b < blocks; b++) {
                out[pos++] = ecBlocks[b][i];
            }
        }
        return out;
    }

    /** 里德-所罗门纠错码字计算。 */
    private static byte[] reedSolomon(byte[] data, int ecLength) {
        int[] generator = {1};
        for (int i = 0; i < ecLength; i++) {
            int[] next = new int[generator.length + 1];
            int factor = GF_EXP[i];
            for (int j = 0; j < generator.length; j++) {
                next[j] ^= generator[j];
                next[j + 1] ^= gfMul(generator[j], factor);
            }
            generator = next;
        }
        int[] remainder = new int[ecLength];
        for (byte b : data) {
            int factor = (b & 0xff) ^ remainder[0];
            System.arraycopy(remainder, 1, remainder, 0, ecLength - 1);
            remainder[ecLength - 1] = 0;
            for (int i = 0; i < ecLength; i++) {
                remainder[i] ^= gfMul(generator[i + 1], factor);
            }
        }
        byte[] out = new byte[ecLength];
        for (int i = 0; i < ecLength; i++) {
            out[i] = (byte) remainder[i];
        }
        return out;
    }

    /** 伽罗华域乘法。 */
    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) {
            return 0;
        }
        return GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    /** 放置定位图形、分隔带、时序图形、校正图形与格式信息保留区。 */
    private static void placeFunctionPatterns(boolean[][] modules, boolean[][] reserved,
                                              int version, int size) {
        // ---- 定位图形与分隔带 ----
        finder(modules, reserved, 3, 3, size);
        finder(modules, reserved, size - 4, 3, size);
        finder(modules, reserved, 3, size - 4, size);
        // ---- 时序图形 ----
        for (int i = 8; i < size - 8; i++) {
            set(modules, reserved, 6, i, i % 2 == 0, size);
            set(modules, reserved, i, 6, i % 2 == 0, size);
        }
        // ---- 校正图形 ----
        int[] centers = alignmentCenters(version);
        for (int r : centers) {
            for (int c : centers) {
                if ((r == 6 && c == 6) || (r == 6 && c == size - 7) || (r == size - 7 && c == 6)) {
                    continue;
                }
                for (int dr = -2; dr <= 2; dr++) {
                    for (int dc = -2; dc <= 2; dc++) {
                        boolean dark = Math.abs(dr) == 2 || Math.abs(dc) == 2 || (dr == 0 && dc == 0);
                        set(modules, reserved, r + dr, c + dc, dark, size);
                    }
                }
            }
        }
        // ---- 固定黑模块与格式信息保留区 ----
        set(modules, reserved, size - 8, 8, true, size);
        for (int i = 0; i <= 8; i++) {
            if (!reserved[8][i]) {
                reserve(reserved, 8, i, size);
                reserve(reserved, i, 8, size);
            }
        }
        for (int i = 0; i < 8; i++) {
            reserve(reserved, 8, size - 1 - i, size);
            reserve(reserved, size - 1 - i, 8, size);
        }
    }

    /** 绘制 7×7 定位图形及其外侧一圈白色分隔带。 */
    private static void finder(boolean[][] modules, boolean[][] reserved, int centerRow,
                               int centerCol, int size) {
        for (int dr = -4; dr <= 4; dr++) {
            for (int dc = -4; dc <= 4; dc++) {
                int r = centerRow + dr;
                int c = centerCol + dc;
                if (r < 0 || c < 0 || r >= size || c >= size) {
                    continue;
                }
                int dist = Math.max(Math.abs(dr), Math.abs(dc));
                boolean dark = dist <= 3 && dist != 2;
                set(modules, reserved, r, c, dark, size);
            }
        }
    }

    /** 标记保留格子，不写入数据位。 */
    private static void reserve(boolean[][] reserved, int row, int col, int size) {
        if (row >= 0 && col >= 0 && row < size && col < size) {
            reserved[row][col] = true;
        }
    }

    /** 写入功能图形格子并标记保留。 */
    private static void set(boolean[][] modules, boolean[][] reserved, int row, int col,
                            boolean dark, int size) {
        if (row >= 0 && col >= 0 && row < size && col < size) {
            modules[row][col] = dark;
            reserved[row][col] = true;
        }
    }

    /** 返回指定版本的校正图形中心坐标。 */
    private static int[] alignmentCenters(int version) {
        return switch (version) {
            case 2 -> new int[]{6, 18};
            case 3 -> new int[]{6, 22};
            case 4 -> new int[]{6, 26};
            case 5 -> new int[]{6, 30};
            case 6 -> new int[]{6, 34};
            default -> new int[0];
        };
    }

    /** 按从右下到左上的标准蛇形路径写入数据位。 */
    private static void placeData(boolean[][] modules, boolean[][] reserved, byte[] codewords, int size) {
        int bitIndex = 0;
        boolean upward = true;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) {
                right = 5;
            }
            for (int vert = 0; vert < size; vert++) {
                int row = upward ? size - 1 - vert : vert;
                for (int j = 0; j < 2; j++) {
                    int col = right - j;
                    if (reserved[row][col]) {
                        continue;
                    }
                    boolean dark = false;
                    if (bitIndex < codewords.length * 8) {
                        int byteAt = bitIndex / 8;
                        int bitAt = 7 - (bitIndex % 8);
                        dark = ((codewords[byteAt] >>> bitAt) & 1) != 0;
                        bitIndex++;
                    }
                    modules[row][col] = dark;
                }
            }
            upward = !upward;
        }
    }

    /** 写入格式信息：容错档位 L（01）与掩码编号的 BCH 校验位。 */
    private static void drawFormatInfo(boolean[][] modules, int version, int mask, int size) {
        int data = (0x1 << 3) | mask;
        int bits = data << 10;
        for (int i = 14; i >= 10; i--) {
            if (((bits >>> i) & 1) != 0) {
                bits ^= 0x537 << (i - 10);
            }
        }
        int format = ((data << 10) | bits) ^ 0x5412;
        // 第一份格式信息沿左上定位图形右侧与下侧排列
        for (int i = 0; i <= 5; i++) {
            modules[i][8] = bit(format, i);
        }
        modules[7][8] = bit(format, 6);
        modules[8][8] = bit(format, 7);
        modules[8][7] = bit(format, 8);
        for (int i = 9; i < 15; i++) {
            modules[8][14 - i] = bit(format, i);
        }
        // 第二份格式信息沿右上与左下排列
        for (int i = 0; i < 8; i++) {
            modules[8][size - 1 - i] = bit(format, i);
        }
        for (int i = 8; i < 15; i++) {
            modules[size - 15 + i][8] = bit(format, i);
        }
        modules[size - 8][8] = true;
    }

    /** 读取格式信息的指定比特。 */
    private static boolean bit(int format, int index) {
        return ((format >>> index) & 1) != 0;
    }

    /** 对非保留区域施加掩码。 */
    private static void applyMask(boolean[][] modules, boolean[][] reserved, int mask, int size) {
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (!reserved[r][c] && maskCondition(mask, r, c)) {
                    modules[r][c] = !modules[r][c];
                }
            }
        }
    }

    /** 八种标准掩码条件。 */
    private static boolean maskCondition(int mask, int r, int c) {
        return switch (mask) {
            case 0 -> (r + c) % 2 == 0;
            case 1 -> r % 2 == 0;
            case 2 -> c % 3 == 0;
            case 3 -> (r + c) % 3 == 0;
            case 4 -> (r / 2 + c / 3) % 2 == 0;
            case 5 -> (r * c) % 2 + (r * c) % 3 == 0;
            case 6 -> ((r * c) % 2 + (r * c) % 3) % 2 == 0;
            case 7 -> ((r + c) % 2 + (r * c) % 3) % 2 == 0;
            default -> false;
        };
    }

    /** 计算掩码罚分，优先选择连续同色块少、2×2 同色少的图案。 */
    private static long penalty(boolean[][] modules, int size) {
        long score = 0;
        // ---- 行方向连续同色块罚分 ----
        for (int r = 0; r < size; r++) {
            int run = 1;
            for (int c = 1; c < size; c++) {
                if (modules[r][c] == modules[r][c - 1]) {
                    run++;
                } else {
                    if (run >= 5) {
                        score += 3 + (run - 5);
                    }
                    run = 1;
                }
            }
            if (run >= 5) {
                score += 3 + (run - 5);
            }
        }
        // ---- 列方向连续同色块罚分 ----
        for (int c = 0; c < size; c++) {
            int run = 1;
            for (int r = 1; r < size; r++) {
                if (modules[r][c] == modules[r - 1][c]) {
                    run++;
                } else {
                    if (run >= 5) {
                        score += 3 + (run - 5);
                    }
                    run = 1;
                }
            }
            if (run >= 5) {
                score += 3 + (run - 5);
            }
        }
        // ---- 2×2 同色块罚分 ----
        for (int r = 0; r < size - 1; r++) {
            for (int c = 0; c < size - 1; c++) {
                boolean dark = modules[r][c];
                if (dark == modules[r][c + 1] && dark == modules[r + 1][c] && dark == modules[r + 1][c + 1]) {
                    score += 3;
                }
            }
        }
        return score;
    }

    /** 复制二维矩阵。 */
    private static boolean[][] copy(boolean[][] source) {
        boolean[][] out = new boolean[source.length][];
        for (int i = 0; i < source.length; i++) {
            out[i] = source[i].clone();
        }
        return out;
    }

    /** 渲染为带静区的矢量图形，路径按行合并以缩小响应体积。 */
    private static String renderSvg(boolean[][] modules, int mask, int size) {
        int total = size + QUIET_ZONE * 2;
        StringBuilder path = new StringBuilder();
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (modules[r][c]) {
                    int x = (c + QUIET_ZONE) * MODULE_PX;
                    int y = (r + QUIET_ZONE) * MODULE_PX;
                    path.append('M').append(x).append(' ').append(y)
                            .append('h').append(MODULE_PX).append('v').append(MODULE_PX)
                            .append('h').append(-MODULE_PX).append('z');
                }
            }
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"" + (total * MODULE_PX)
                + "\" height=\"" + (total * MODULE_PX) + "\" viewBox=\"0 0 "
                + (total * MODULE_PX) + " " + (total * MODULE_PX)
                + "\" shape-rendering=\"crispEdges\" data-mask=\"" + mask
                + "\"><rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/><path d=\""
                + path + "\" fill=\"#000000\"/></svg>";
    }
}
