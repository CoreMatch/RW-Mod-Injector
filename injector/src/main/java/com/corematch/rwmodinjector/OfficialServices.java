package com.corematch.rwmodinjector;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Gyllir mode intercepts the official master-server surface before network
 * activity: list/lookup, host add/update/remove, self-address discovery,
 * error reports, background retries and shutdown cleanup all stay local.
 */
final class OfficialServices {
    private static final String TARGET = "com/corrodinggames/rts/gameFramework/j/n";
    private static final Set<String> BLOCKED = new HashSet<String>(Arrays.asList(
            "a(Ljava/util/List;ZLcom/corrodinggames/rts/gameFramework/j/s;)V",
            "a(Ljava/util/List;ZLcom/corrodinggames/rts/gameFramework/j/s;[Ljava/lang/String;)V",
            "a(Ljava/util/List;Ljava/lang/String;)Ljava/lang/String;",
            "a(Ljava/util/List;)Ljava/io/BufferedReader;",
            "a(Ljava/util/List;I)Ljava/io/BufferedReader;",
            "a(Ljava/util/List;Z[Ljava/lang/String;IZ)Ljava/io/BufferedReader;",
            "a(Ljava/util/List;Ljava/lang/String;Z)Lcom/corrodinggames/rts/gameFramework/j/t;",
            "b(Ljava/lang/String;)Lcom/corrodinggames/rts/gameFramework/j/g;",
            "c(Ljava/lang/String;)Lcom/corrodinggames/rts/gameFramework/j/g;",
            "a()V",
            "a(Ljava/util/List;Ljava/lang/String;Ljava/lang/String;)V",
            "b(Ljava/util/List;)V",
            "b()V",
            "c()V",
            "d()V",
            "a(Ljava/lang/String;Ljava/lang/String;)V",
            "a(Lcom/corrodinggames/rts/gameFramework/j/w;Ljava/lang/String;ILjava/lang/String;)V"));

    private OfficialServices() {
    }

    static boolean isBlocked(String method, String descriptor) {
        return BLOCKED.contains(method + descriptor);
    }

    static void emitDefault(MethodVisitor target, String descriptor) {
        int end = descriptor.indexOf(')');
        String returns = descriptor.substring(end + 1);
        switch (returns.charAt(0)) {
            case 'V':
                target.visitInsn(Opcodes.RETURN);
                break;
            case 'Z':
            case 'B':
            case 'C':
            case 'S':
            case 'I':
                target.visitInsn(Opcodes.ICONST_0);
                target.visitInsn(Opcodes.IRETURN);
                break;
            case 'J':
                target.visitInsn(Opcodes.LCONST_0);
                target.visitInsn(Opcodes.LRETURN);
                break;
            case 'F':
                target.visitInsn(Opcodes.FCONST_0);
                target.visitInsn(Opcodes.FRETURN);
                break;
            case 'D':
                target.visitInsn(Opcodes.DCONST_0);
                target.visitInsn(Opcodes.DRETURN);
                break;
            default:
                target.visitInsn(Opcodes.ACONST_NULL);
                target.visitInsn(Opcodes.ARETURN);
                break;
        }
    }
}
