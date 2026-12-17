package io.github.jartextsearch.index;

import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * Zero-dependency JVM .class constant pool and LineNumberTable parser.
 */
public final class ClassBytecodeLocator {

    private static final Set<String> JVM_ATTR_NAMES = Set.of(
            "Code",
            "LineNumberTable",
            "LocalVariableTable",
            "LocalVariableTypeTable",
            "StackMapTable",
            "Exceptions",
            "InnerClasses",
            "Signature",
            "SourceFile",
            "ConstantValue",
            "RuntimeVisibleAnnotations",
            "RuntimeInvisibleAnnotations",
            "RuntimeVisibleParameterAnnotations",
            "RuntimeInvisibleParameterAnnotations",
            "RuntimeVisibleTypeAnnotations",
            "RuntimeInvisibleTypeAnnotations",
            "AnnotationDefault",
            "BootstrapMethods",
            "MethodParameters",
            "NestHost",
            "NestMembers",
            "PermittedSubclasses",
            "Record",
            "Deprecated",
            "Synthetic",
            "EnclosingMethod",
            "SourceDebugExtension",
            "Module",
            "ModulePackages",
            "ModuleMainClass",
            "<init>",
            "<clinit>",
            "this"
    );

    private ClassBytecodeLocator() {
    }

    public static final class MethodLocation {
        public final String methodName;
        public final int lineNumber;

        public MethodLocation(String methodName, int lineNumber) {
            this.methodName = methodName;
            this.lineNumber = lineNumber;
        }
    }

    /**
     * Extracts string literals referenced by CONSTANT_String entries plus non-metadata UTF-8 entries
     * (such as annotation string values), skipping bytecode descriptors, class/member names, and JVM attributes
     * to keep memory footprint small.
     */
    public static String extractSearchableText(byte[] data) {
        if (data == null || data.length < 10 || !isClassFile(data)) {
            return "";
        }
        try {
            int pos = 8;
            int cpCount = readU2(data, pos);
            pos += 2;
            if (cpCount <= 1) {
                return "";
            }

            int[] utf8Offsets = new int[cpCount];
            int[] utf8Lengths = new int[cpCount];
            boolean[] isStringTarget = new boolean[cpCount];
            boolean[] isMetadataUtf8 = new boolean[cpCount];

            for (int i = 1; i < cpCount && pos < data.length; i++) {
                int tag = data[pos++] & 0xFF;
                switch (tag) {
                    case 1: { // Utf8
                        if (pos + 2 > data.length) {
                            pos = data.length;
                            break;
                        }
                        int len = readU2(data, pos);
                        pos += 2;
                        if (pos + len > data.length) {
                            pos = data.length;
                            break;
                        }
                        if (len > 0) {
                            utf8Offsets[i] = pos;
                            utf8Lengths[i] = len;
                        }
                        pos += len;
                        break;
                    }
                    case 8: { // String
                        if (pos + 2 > data.length) {
                            pos = data.length;
                            break;
                        }
                        int idx = readU2(data, pos);
                        if (idx > 0 && idx < cpCount) {
                            isStringTarget[idx] = true;
                        }
                        pos += 2;
                        break;
                    }
                    case 7:  // Class
                    case 16: // MethodType
                    case 19: // Module
                    case 20: // Package
                    {
                        if (pos + 2 > data.length) {
                            pos = data.length;
                            break;
                        }
                        int idx = readU2(data, pos);
                        if (idx > 0 && idx < cpCount) {
                            isMetadataUtf8[idx] = true;
                        }
                        pos += 2;
                        break;
                    }
                    case 12: { // NameAndType
                        if (pos + 4 > data.length) {
                            pos = data.length;
                            break;
                        }
                        int nameIdx = readU2(data, pos);
                        int descIdx = readU2(data, pos + 2);
                        if (nameIdx > 0 && nameIdx < cpCount) {
                            isMetadataUtf8[nameIdx] = true;
                        }
                        if (descIdx > 0 && descIdx < cpCount) {
                            isMetadataUtf8[descIdx] = true;
                        }
                        pos += 4;
                        break;
                    }
                    case 3:
                    case 4:
                    case 9:
                    case 10:
                    case 11:
                    case 17:
                    case 18:
                        pos += 4;
                        break;
                    case 5:
                    case 6:
                        pos += 8;
                        i++;
                        break;
                    case 15:
                        pos += 3;
                        break;
                    default:
                        pos = data.length;
                        break;
                }
            }

            StringBuilder sb = new StringBuilder(Math.min(data.length / 4 + 64, 2048));
            for (int i = 1; i < cpCount; i++) {
                int len = utf8Lengths[i];
                if (len <= 0) {
                    continue;
                }
                int off = utf8Offsets[i];
                if (isStringTarget[i]) {
                    sb.append(new String(data, off, len, StandardCharsets.UTF_8)).append('\n');
                    continue;
                }
                if (isMetadataUtf8[i] || len < 2) {
                    continue;
                }
                if (looksLikeJvmDescriptor(data, off, len)) {
                    continue;
                }
                String s = new String(data, off, len, StandardCharsets.UTF_8);
                if (JVM_ATTR_NAMES.contains(s)) {
                    continue;
                }
                sb.append(s).append('\n');
            }
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean looksLikeJvmDescriptor(byte[] data, int off, int len) {
        byte first = data[off];
        byte last = data[off + len - 1];
        // Method descriptor: (...)V or (...)L...;
        if (first == '(') {
            for (int i = off + 1; i < off + len; i++) {
                byte b = data[i];
                if (b == ' ' || b == '\t' || b == '\n' || b == '\r') {
                    return false;
                }
                if (b == ')') {
                    return i + 1 < off + len;
                }
            }
            return false;
        }
        // Class/array descriptor: Ljava/lang/String; or [Ljava/lang/String;
        if ((first == 'L' || first == '[') && last == ';') {
            for (int i = off + 1; i < off + len - 1; i++) {
                byte b = data[i];
                if (b == ' ' || b == '\t' || b == '\n' || b == '\r') {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * Finds the first method and source line number whose bytecode loads a string constant matching primaryKeyword.
     */
    public static @Nullable MethodLocation findMethodAndLine(byte[] data, String primaryKeyword, boolean caseSensitive) {
        if (data == null || data.length < 10 || !isClassFile(data) || primaryKeyword == null || primaryKeyword.isEmpty()) {
            return null;
        }
        try {
            int pos = 8;
            int cpCount = readU2(data, pos);
            pos += 2;

            String[] utf8Pool = new String[cpCount];
            int[] stringTargets = new int[cpCount];
            Set<Integer> matchedUtf8 = new HashSet<>();

            for (int i = 1; i < cpCount; i++) {
                int tag = data[pos++] & 0xFF;
                switch (tag) {
                    case 1: {
                        int len = readU2(data, pos);
                        pos += 2;
                        String s = new String(data, pos, len, StandardCharsets.UTF_8);
                        pos += len;
                        utf8Pool[i] = s;
                        if (containsText(s, primaryKeyword, caseSensitive)) {
                            matchedUtf8.add(i);
                        }
                        break;
                    }
                    case 8: {
                        stringTargets[i] = readU2(data, pos);
                        pos += 2;
                        break;
                    }
                    case 3:
                    case 4:
                    case 9:
                    case 10:
                    case 11:
                    case 12:
                    case 17:
                    case 18:
                        pos += 4;
                        break;
                    case 5:
                    case 6:
                        pos += 8;
                        i++;
                        break;
                    case 7:
                    case 16:
                    case 19:
                    case 20:
                        pos += 2;
                        break;
                    case 15:
                        pos += 3;
                        break;
                    default:
                        return null;
                }
            }

            Set<Integer> matchedStringIdx = new HashSet<>();
            for (int i = 1; i < cpCount; i++) {
                if (stringTargets[i] > 0 && matchedUtf8.contains(stringTargets[i])) {
                    matchedStringIdx.add(i);
                }
            }
            if (matchedStringIdx.isEmpty()) {
                return null;
            }

            // access_flags(2) + this_class(2) + super_class(2)
            pos += 6;
            int ifaceCount = readU2(data, pos);
            pos += 2 + ifaceCount * 2;

            // skip fields
            int fieldCount = readU2(data, pos);
            pos += 2;
            for (int f = 0; f < fieldCount; f++) {
                pos += 6;
                int ac = readU2(data, pos);
                pos += 2;
                for (int a = 0; a < ac; a++) {
                    pos += 2;
                    int alen = readS4(data, pos);
                    pos += 4 + alen;
                }
            }

            // inspect methods
            int methodCount = readU2(data, pos);
            pos += 2;
            for (int m = 0; m < methodCount; m++) {
                int nameIdx = readU2(data, pos + 2);
                pos += 6;
                int ac = readU2(data, pos);
                pos += 2;
                String methodName = (nameIdx > 0 && nameIdx < cpCount && utf8Pool[nameIdx] != null)
                        ? utf8Pool[nameIdx]
                        : "<clinit>";

                for (int a = 0; a < ac; a++) {
                    int attrNameIdx = readU2(data, pos);
                    int attrLen = readS4(data, pos + 2);
                    int attrStart = pos + 6;
                    pos = attrStart + attrLen;

                    if (attrNameIdx <= 0 || attrNameIdx >= cpCount || !"Code".equals(utf8Pool[attrNameIdx])) {
                        continue;
                    }
                    int codeLen = readS4(data, attrStart + 4);
                    int codeStart = attrStart + 8;
                    int hitPc = findLdcPc(data, codeStart, codeLen, matchedStringIdx);
                    if (hitPc < 0) {
                        continue;
                    }

                    int sub = codeStart + codeLen;
                    int excLen = readU2(data, sub);
                    sub += 2 + excLen * 8;
                    int subAc = readU2(data, sub);
                    sub += 2;
                    int bestLine = 1;
                    for (int sa = 0; sa < subAc; sa++) {
                        int saIdx = readU2(data, sub);
                        int saLen = readS4(data, sub + 2);
                        int saPos = sub + 6;
                        sub = saPos + saLen;
                        if (saIdx > 0 && saIdx < cpCount && "LineNumberTable".equals(utf8Pool[saIdx])) {
                            int lntLen = readU2(data, saPos);
                            int p = saPos + 2;
                            for (int k = 0; k < lntLen; k++) {
                                int startPc = readU2(data, p);
                                int lineNo = readU2(data, p + 2);
                                p += 4;
                                if (startPc <= hitPc) {
                                    bestLine = lineNo;
                                } else {
                                    break;
                                }
                            }
                        }
                    }
                    return new MethodLocation(methodName, bestLine);
                }
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    public static int findResourceLine(String text, String primaryKeyword, boolean caseSensitive) {
        if (text == null || primaryKeyword == null || primaryKeyword.isEmpty()) {
            return 1;
        }
        int idx = indexOfText(text, primaryKeyword, 0, text.length(), caseSensitive);
        if (idx < 0) {
            return 1;
        }
        int line = 1;
        for (int i = 0; i < idx; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    public static boolean containsText(String haystack, String needle, boolean caseSensitive) {
        return indexOfText(haystack, needle, 0, haystack.length(), caseSensitive) >= 0;
    }

    public static int indexOfText(String haystack, String needle, int fromIndex, int endIndex, boolean caseSensitive) {
        if (haystack == null || needle == null) {
            return -1;
        }
        int needleLen = needle.length();
        int safeEnd = Math.min(endIndex, haystack.length());
        int safeStart = Math.max(0, fromIndex);
        if (needleLen == 0) {
            return Math.min(safeStart, safeEnd);
        }
        int maxStart = safeEnd - needleLen;
        if (safeStart > maxStart) {
            return -1;
        }
        if (caseSensitive) {
            int idx = haystack.indexOf(needle, safeStart);
            return (idx >= 0 && idx <= maxStart) ? idx : -1;
        }
        char first = needle.charAt(0);
        char firstLower = toLowerChar(first);
        char firstUpper = toUpperChar(first);
        for (int i = safeStart; i <= maxStart; i++) {
            char c = haystack.charAt(i);
            if (c != firstLower && c != firstUpper && toLowerChar(c) != firstLower) {
                continue;
            }
            if (haystack.regionMatches(true, i, needle, 0, needleLen)) {
                return i;
            }
        }
        return -1;
    }

    private static char toLowerChar(char c) {
        if (c >= 'A' && c <= 'Z') {
            return (char) (c + 32);
        }
        return c < 128 ? c : Character.toLowerCase(c);
    }

    private static char toUpperChar(char c) {
        if (c >= 'a' && c <= 'z') {
            return (char) (c - 32);
        }
        return c < 128 ? c : Character.toUpperCase(c);
    }

    private static int findLdcPc(byte[] data, int codeStart, int codeLen, Set<Integer> targets) {
        int pc = 0;
        while (pc < codeLen) {
            int op = data[codeStart + pc] & 0xFF;
            if (op == 0x12 && pc + 1 < codeLen) {
                int idx = data[codeStart + pc + 1] & 0xFF;
                if (targets.contains(idx)) {
                    return pc;
                }
                pc += 2;
            } else if (op == 0x13 && pc + 2 < codeLen) {
                int idx = readU2(data, codeStart + pc + 1);
                if (targets.contains(idx)) {
                    return pc;
                }
                pc += 3;
            } else if (op == 0x14) {
                pc += 3;
            } else if (op == 0x10 || (op >= 0x15 && op <= 0x19) || (op >= 0x36 && op <= 0x3A) || op == 0xA9 || op == 0xBC) {
                pc += 2;
            } else if (op == 0x11 || op == 0x84 || (op >= 0x99 && op <= 0xA8) || (op >= 0xB2 && op <= 0xB8)
                    || op == 0xBB || op == 0xBD || op == 0xC0 || op == 0xC1 || op == 0xC6 || op == 0xC7) {
                pc += 3;
            } else if (op == 0xC5) {
                pc += 4;
            } else if (op == 0xB9 || op == 0xBA || op == 0xC8 || op == 0xC9) {
                pc += 5;
            } else if (op == 0xC4 && pc + 1 < codeLen) {
                int nextOp = data[codeStart + pc + 1] & 0xFF;
                pc += (nextOp == 0x84) ? 6 : 4;
            } else if (op == 0xAA) { // tableswitch
                int pad = (4 - ((pc + 1) % 4)) % 4;
                int base = pc + 1 + pad;
                if (base + 12 > codeLen) {
                    break;
                }
                int low = readS4(data, codeStart + base + 4);
                int high = readS4(data, codeStart + base + 8);
                if (high < low) {
                    break;
                }
                long nextPc = base + 12L + ((long) high - (long) low + 1L) * 4L;
                if (nextPc <= pc || nextPc > codeLen) {
                    break;
                }
                pc = (int) nextPc;
            } else if (op == 0xAB) { // lookupswitch
                int pad = (4 - ((pc + 1) % 4)) % 4;
                int base = pc + 1 + pad;
                if (base + 8 > codeLen) {
                    break;
                }
                int npairs = readS4(data, codeStart + base + 4);
                if (npairs < 0) {
                    break;
                }
                long nextPc = base + 8L + (long) npairs * 8L;
                if (nextPc <= pc || nextPc > codeLen) {
                    break;
                }
                pc = (int) nextPc;
            } else {
                pc += 1;
            }
        }
        return -1;
    }

    private static boolean isClassFile(byte[] data) {
        return (data[0] & 0xFF) == 0xCA
                && (data[1] & 0xFF) == 0xFE
                && (data[2] & 0xFF) == 0xBA
                && (data[3] & 0xFF) == 0xBE;
    }

    private static int readU2(byte[] data, int pos) {
        return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    }

    private static int readS4(byte[] data, int pos) {
        return ((data[pos] & 0xFF) << 24)
                | ((data[pos + 1] & 0xFF) << 16)
                | ((data[pos + 2] & 0xFF) << 8)
                | (data[pos + 3] & 0xFF);
    }
}
