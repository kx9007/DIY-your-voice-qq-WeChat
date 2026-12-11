package com.kx.voicehook.send;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 在单个 dex 里按「字符串锚点」定位目标类。
 *
 * <p>核心思想：微信混淆了类名、方法名，但<b>日志 TAG 这类字符串常量不会混淆</b>。
 * VoiceLogic 里必然有 {@code "MicroMsg.VoiceLogic"}。找到引用它的类，就找到了
 * VoiceLogic；方法再由反射按签名挑。整个过程不依赖任何写死的混淆名，
 * 所以微信升级、混淆表全换之后依然能自动定位。
 *
 * <p>一个锚点常常命中多个类（例如 {@code "MicroMsg.NetSceneQueue"} 会被队列、
 * 队列桶、调试命令等同时引用），因此这里返回<b>全部候选</b>连同类属性，
 * 由 {@link DexResolver} 再用「FINAL / 继承关系 / 方法签名」二次筛选。
 */
final class DexAnchor {

    /** 一个锚点命中的候选类 */
    static final class Candidate {
        final String className;
        final int accessFlags;
        /** 方法签名：name + 形参类型（Object 用类名表示），用于二次筛选 */
        final List<String> methodSignatures = new ArrayList<>();

        Candidate(String className, int accessFlags) {
            this.className = className;
            this.accessFlags = accessFlags;
        }

        boolean isFinal() {
            return (accessFlags & 0x0010) != 0;
        }

        boolean isAbstract() {
            return (accessFlags & 0x0400) != 0;
        }

        @Override
        public String toString() {
            return className + (isFinal() ? "(final)" : "");
        }
    }

    private DexAnchor() {
    }

    /** 扫描 dex，返回所有引用了 anchor 字符串的类（整串精确匹配） */
    static List<Candidate> findAll(byte[] d, String anchor) {
        return findAll(d, java.util.Collections.singletonList(anchor), false);
    }

    /**
     * 多关键词扫描（任一命中即可）。
     *
     * @param anchors   关键词列表
     * @param contains  true=子串匹配（日志 TAG 前缀变动也能命中），false=整串相等
     */
    static List<Candidate> findAll(byte[] d, List<String> anchors, boolean contains) {
        List<Candidate> out = new ArrayList<>();
        if (anchors == null || anchors.isEmpty()) {
            return out;
        }
        try {
            findAllInternal(d, anchors, contains, out);
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void findAllInternal(byte[] d, List<String> anchors, boolean contains,
                                        List<Candidate> out) {
        if (d.length < 112) {
            return;
        }
        int stringIdsSize = u4(d, 56);
        int stringIdsOff = u4(d, 60);
        int typeIdsSize = u4(d, 64);
        int typeIdsOff = u4(d, 68);
        int methodIdsSize = u4(d, 88);
        int methodIdsOff = u4(d, 92);
        int classDefsSize = u4(d, 96);
        int classDefsOff = u4(d, 100);
        if (stringIdsSize <= 0 || typeIdsSize <= 0 || classDefsSize <= 0) {
            return;
        }

        // 目标串下标：任一关键词命中即可
        List<Integer> targets = new ArrayList<>();
        for (int i = 0; i < stringIdsSize; i++) {
            int dataOff = u4(d, stringIdsOff + i * 4);
            if (dataOff <= 0 || dataOff >= d.length) {
                continue;
            }
            for (String anchor : anchors) {
                if (anchor != null && !anchor.isEmpty() && matches(d, dataOff, anchor, contains)) {
                    targets.add(i);
                    break;
                }
            }
        }
        if (targets.isEmpty()) {
            return;
        }

        // method_id -> 方法名（用于补全签名信息）
        Map<Integer, String> methodNames = new LinkedHashMap<>();
        for (int i = 0; i < methodIdsSize; i++) {
            int nameIdx = u4(d, methodIdsOff + i * 8 + 4);
            if (nameIdx < 0 || nameIdx >= stringIdsSize) {
                continue;
            }
            int off = u4(d, stringIdsOff + nameIdx * 4);
            if (off <= 0 || off >= d.length) {
                continue;
            }
            int[] cur = {off};
            int len = uleb(d, cur);
            if (cur[0] + len <= d.length) {
                methodNames.put(i, new String(d, cur[0], len));
            }
        }

        for (int c = 0; c < classDefsSize; c++) {
            int defOff = classDefsOff + c * 32;
            if (defOff + 32 > d.length) {
                break;
            }
            int classIdx = u4(d, defOff);
            int access = u4(d, defOff + 4);
            int classDataOff = u4(d, defOff + 24);
            if (classIdx < 0 || classIdx >= typeIdsSize || classDataOff <= 0 || classDataOff >= d.length) {
                continue;
            }
            int typeIdx = u4(d, typeIdsOff + classIdx * 4);
            if (typeIdx < 0 || typeIdx >= stringIdsSize) {
                continue;
            }
            String className = descriptor(d, u4(d, stringIdsOff + typeIdx * 4));
            if (className == null) {
                continue;
            }
            Candidate candidate = new Candidate(className, access);
            if (classDataReferences(d, classDataOff, targets, methodNames, candidate)) {
                out.add(candidate);
            }
        }
    }

    private static boolean classDataReferences(byte[] d, int classDataOff, List<Integer> targets,
                                               Map<Integer, String> methodNames,
                                               Candidate candidate) {
        int[] cur = {classDataOff};
        int staticFields = uleb(d, cur);
        int instanceFields = uleb(d, cur);
        int directMethods = uleb(d, cur);
        int virtualMethods = uleb(d, cur);
        int totalMethods = directMethods + virtualMethods;

        for (int i = 0; i < staticFields + instanceFields; i++) {
            uleb(d, cur);
            uleb(d, cur);
            if (cur[0] < 0 || cur[0] >= d.length) {
                return false;
            }
        }
        boolean hit = false;
        for (int i = 0; i < totalMethods; i++) {
            int methodIdx = uleb(d, cur);
            uleb(d, cur);                    // access_flags
            int codeOff = uleb(d, cur);
            if (cur[0] < 0 || cur[0] > d.length) {
                return hit;
            }
            if (codeOff > 0 && codeOff < d.length && codeReferences(d, codeOff, targets)) {
                hit = true;
                String name = methodNames.get(methodIdx);
                if (name != null && !candidate.methodSignatures.contains(name)) {
                    candidate.methodSignatures.add(name);
                }
            }
        }
        return hit;
    }

    private static boolean codeReferences(byte[] d, int codeOff, List<Integer> targets) {
        int insnsSize = u4(d, codeOff + 12);
        int insnsOff = codeOff + 16;
        if (insnsSize <= 0 || insnsOff + insnsSize * 2 > d.length) {
            return false;
        }
        int i = 0;
        while (i < insnsSize) {
            int u = (d[insnsOff + i * 2] & 0xFF) | ((d[insnsOff + i * 2 + 1] & 0xFF) << 8);
            int op = u & 0xFF;
            if (op == 0x1A && i + 1 < insnsSize) {
                int idx = (d[insnsOff + (i + 1) * 2] & 0xFF)
                        | ((d[insnsOff + (i + 1) * 2 + 1] & 0xFF) << 8);
                if (targets.contains(idx)) {
                    return true;
                }
                i += 2;
                continue;
            }
            if (op == 0x1B && i + 2 < insnsSize) {
                int idx = (d[insnsOff + (i + 1) * 2] & 0xFF)
                        | ((d[insnsOff + (i + 1) * 2 + 1] & 0xFF) << 8)
                        | ((d[insnsOff + (i + 2) * 2] & 0xFF) << 16)
                        | ((d[insnsOff + (i + 2) * 2 + 1] & 0xFF) << 24);
                if (targets.contains(idx)) {
                    return true;
                }
                i += 3;
                continue;
            }
            i += widthOf(op);
        }
        return false;
    }

    /** 指令占几个 16-bit 单元。认错了也只影响扫描精度，不会崩（靠 const-string 特例兜住） */
    private static int widthOf(int op) {
        switch (op) {
            case 0x02: case 0x05: case 0x08: case 0x13: case 0x15: case 0x16:
            case 0x19: case 0x1A: case 0x1C: case 0x1F: case 0x20: case 0x22:
            case 0x23: case 0x29: case 0xFE: case 0xFF:
                return 2;
            case 0x03: case 0x06: case 0x09: case 0x14: case 0x17: case 0x1B:
            case 0x24: case 0x25: case 0x26: case 0x2A: case 0x2B: case 0x2C:
            case 0xFA: case 0xFB: case 0xFC: case 0xFD:
                return 3;
            case 0x18:
                return 5;
            default:
                return 1;
        }
    }

    private static boolean matches(byte[] d, int dataOff, String anchor, boolean contains) {
        int[] cur = {dataOff};
        int len = uleb(d, cur);   // MUTF-8 字节长度，cur[0] 前进到数据起点
        int p = cur[0];
        int need = anchor.length();
        if (contains) {
            // 子串匹配：在 [p, p+len) 里逐位置比对（关键词为 ASCII，按字节匹配）
            for (int start = p; start + need <= p + len && start + need <= d.length; start++) {
                boolean ok = true;
                for (int i = 0; i < need; i++) {
                    if (d[start + i] != (byte) anchor.charAt(i)) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    return true;
                }
            }
            return false;
        }
        if (p + need > d.length || need != len) {
            return false;
        }
        for (int i = 0; i < need; i++) {
            if (d[p + i] != (byte) anchor.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static String descriptor(byte[] d, int dataOff) {
        if (dataOff <= 0 || dataOff >= d.length) {
            return null;
        }
        int[] cur = {dataOff};
        int len = uleb(d, cur);
        int p = cur[0];
        if (p + len > d.length) {
            return null;
        }
        String s = new String(d, p, len);
        if (s.startsWith("L") && s.endsWith(";")) {
            return s.substring(1, s.length() - 1).replace('/', '.');
        }
        return null;
    }

    private static int u4(byte[] d, int off) {
        if (off < 0 || off + 4 > d.length) {
            return -1;
        }
        return (d[off] & 0xFF)
                | ((d[off + 1] & 0xFF) << 8)
                | ((d[off + 2] & 0xFF) << 16)
                | ((d[off + 3] & 0xFF) << 24);
    }

    private static int uleb(byte[] d, int[] cur) {
        int off = cur[0];
        int result = 0;
        int shift = 0;
        while (true) {
            if (off >= d.length) {
                cur[0] = d.length;
                return 0;
            }
            int b = d[off++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
            if (shift > 28) {
                break;
            }
        }
        cur[0] = off;
        return result;
    }
}
