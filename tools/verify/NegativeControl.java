// ============================================================================
// NegativeControl - 为 VerifyJar 工具生成"负向对照" jar
//
// 从真实构建产物复制一份 jar，只对指定 class 做两处故意破坏（其余条目原样复制）：
//   1) 把第一个 net.minecraft.method_XXXX 调用名改成不存在的 method_999999
//   2) 把第二个 net.minecraft 引用的 owner 类改成不存在的 net.minecraft.class_999999
// 用 VerifyJar 校验这份 jar，必须报出至少 2 个 ERROR（否则说明校验工具有漏检）。
//
// 编译/运行（离线）：
//   & javac -encoding UTF-8 --release 21 -cp "<asm>" -d build\verify-tool tools\verify\NegativeControl.java
//   & java -cp "build\verify-tool;<asm>" NegativeControl `
//       build\agop-container-index-0.1.0.jar build\verify-negative-control.jar
// ============================================================================
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class NegativeControl {

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("用法: NegativeControl <源.jar> <输出.jar> [要破坏的class内部名,默认 world/agop/containerindex/mc/McApi]");
            System.out.println("示例: NegativeControl build\\agop-container-index-0.1.0.jar build\\verify-negative-control.jar");
            System.exit(2);
        }
        Path srcJar = Paths.get(args[0]);
        Path outJar = Paths.get(args[1]);
        String targetClass = args.length > 2 ? args[2] : "world/agop/containerindex/mc/McApi";
        String targetEntry = targetClass + ".class";

        int patchedClasses = 0;
        try (ZipFile zf = new ZipFile(srcJar.toFile());
             ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outJar))) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                zos.putNextEntry(new ZipEntry(e.getName()));
                if (e.isDirectory() || !e.getName().endsWith(".class")) {
                    if (!e.isDirectory()) {
                        try (InputStream in = zf.getInputStream(e)) {
                            in.transferTo(zos);
                        }
                    }
                    zos.closeEntry();
                    continue;
                }
                byte[] bytes;
                try (InputStream in = zf.getInputStream(e)) {
                    bytes = in.readAllBytes();
                }
                if (e.getName().equals(targetEntry)) {
                    bytes = patch(bytes);
                    patchedClasses++;
                }
                zos.write(bytes);
                zos.closeEntry();
            }
        }
        System.out.println("[NegativeControl] wrote " + outJar.toAbsolutePath());
        System.out.println("[NegativeControl] patched classes = " + patchedClasses
                + " (expected 1, target=" + targetEntry + ")");
        if (patchedClasses != 1) {
            System.out.println("[NegativeControl] WARNING: 未命中目标 class，负向对照可能无效");
        }
    }

    static byte[] patch(byte[] bytes) {
        ClassReader cr = new ClassReader(bytes);
        ClassWriter cw = new ClassWriter(0);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            boolean doneName;
            boolean doneOwner;
            int patched;

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM9, mv) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
                        if (!doneName && owner.startsWith("net/minecraft/") && name.startsWith("method_")) {
                            doneName = true;
                            patched++;
                            name = "method_999999"; // 故意写错的 intermediary 方法名
                        } else if (!doneOwner && owner.startsWith("net/minecraft/")) {
                            doneOwner = true;
                            patched++;
                            owner = "net/minecraft/class_999999"; // 故意写错的 intermediary 类名
                        }
                        super.visitMethodInsn(opcode, owner, name, descriptor, itf);
                    }
                };
            }

            @Override
            public void visitEnd() {
                System.out.println("[NegativeControl] patched refs in class: " + patched);
                super.visitEnd();
            }
        }, 0);
        return cw.toByteArray();
    }
}
