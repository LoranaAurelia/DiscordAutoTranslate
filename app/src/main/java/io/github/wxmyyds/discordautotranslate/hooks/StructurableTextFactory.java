package io.github.wxmyyds.discordautotranslate.hooks;

import io.github.wxmyyds.discordautotranslate.core.ProjectLog;

import androidx.annotation.Nullable;

import io.github.wxmyyds.discordautotranslate.core.HookConfiguration;
import io.github.wxmyyds.discordautotranslate.core.Reflect;
import io.github.wxmyyds.discordautotranslate.core.TextExtractor;

import java.lang.reflect.Constructor;
import java.util.List;

/**
 * 构造 Discord 的 {@code StructurableText} 实例（需求 §7 阶段 3）。
 *
 * <p>按配置指定的 StructurableText 类型构造 Primitive 与 Annotated 实例。
 * <ul>
 *   <li>{@code AnnotatedStructurableText} → 渲染内容节点列表；</li>
 *   <li>{@code PrimitiveStructurableText} → 整体当纯文本；</li>
 *   <li>其他类型 → 抛 {@code RuntimeException}。</li>
 * </ul>
 *
 * <p>为译文优先保留 Annotated 结构；若构造失败，调用方继续使用原始正文。</p>
 */
public final class StructurableTextFactory {

    private static volatile Constructor<?> sPrimitiveCtor;
    private static volatile Constructor<?> sAnnotatedCtor;
    private static volatile Constructor<?> sTextCtor;

    private StructurableTextFactory() {
    }

    /** 由模块入口在拿到目标 ClassLoader 后初始化。 */
    public static void init(@Nullable ClassLoader cl, HookConfiguration config) {
        Class<?> primitiveClass = Reflect.loadClass(cl, config.typeClass("PrimitiveStructurableText"));
        Class<?> annotatedClass = Reflect.loadClass(cl, config.typeClass("AnnotatedStructurableText"));
        sPrimitiveCtor = ctorOf(primitiveClass, String.class);
        sAnnotatedCtor = ctorOf(annotatedClass, List.class);
        sTextCtor = ctorOf(Reflect.loadClass(cl, config.typeClass("TextContentNode")), String.class);

    }

    @Nullable
    private static Constructor<?> ctorOf(@Nullable Class<?> cls, Class<?>... params) {
        if (cls == null) {
            return null;
        }
        try {
            Constructor<?> c = cls.getDeclaredConstructor(params);
            c.setAccessible(true);
            return c;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void reset() {
        sPrimitiveCtor = null;
        sAnnotatedCtor = null;
        sTextCtor = null;
    }

    /** 构造 {@code PrimitiveStructurableText(text)}；不可用时返回 null。 */
    @Nullable
    public static Object primitive(@Nullable String text) {
        Constructor<?> ctor = sPrimitiveCtor;
        if (ctor == null || text == null) {
            return null;
        }
        try {
            return ctor.newInstance(text);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 构造 {@code AnnotatedStructurableText(List<ContentNode>)}；不可用时返回 null。 */
    @Nullable
    public static Object annotated(@Nullable List<?> nodes) {
        Constructor<?> ctor = sAnnotatedCtor;
        if (ctor == null || nodes == null) {
            return null;
        }
        try {
            return ctor.newInstance(nodes);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 为译文构造替换用的 StructurableText。
     *
     * <p>策略：优先保留原类型与 Markdown 结构。</p>
     *
     * @param original      原始 StructurableText（用于判断类型与取节点树）
     * @param translated    译文
     * @return 替换对象；无法构造时返回 null（调用方应保持原文）
     */
    @Nullable
    static Object forPlannedTranslation(@Nullable Object original, String translated,
                                       @Nullable TextExtractor.Result extracted) {
        return forPlannedTranslation(original, translated, extracted, false);
    }

    @Nullable
    static Object forPlannedTranslation(@Nullable Object original, String translated,
                                       @Nullable TextExtractor.Result extracted, boolean bilingual) {
        if (original == null || translated == null || extracted == null) {
            return rejectFactory("INVALID_INPUT");
        }

        // 1) 原始是 Annotated：尝试保留 Markdown 结构。
        if (ContentNodes.isAnnotated(original)) {
            if (extracted.tree == null) return rejectFactory("MISSING_TREE");
            List<Object> replaced = ContentNodes.replacePlanned(extracted.tree, translated);
            if (replaced == null) return null; // Already classified at the content replacement boundary.
            if (bilingual) {
                // Preserve the two native node trees; extracted.text contains internal markers.
                try {
                    Constructor<?> textCtor = sTextCtor;
                    if (textCtor == null) return rejectFactory("TEXT_CONSTRUCTOR");
                    List<io.github.wxmyyds.discordautotranslate.core.ContentTree.Node> originals =
                            extracted.tree.root.children;
                    // A single ordinary native text node can carry both lines itself.
                    // No adjacent-node boundary or host text-node coalescing is involved.
                    if (originals.size() == 1 && replaced.size() == 1
                            && originals.get(0).kind == io.github.wxmyyds.discordautotranslate.core.ContentTree.Kind.TEXT
                            && originals.get(0).text != null) {
                        Object nativeText = replaced.get(0);
                        String translatedText = Reflect.callString(nativeText, "getContent");
                        if (translatedText != null) {
                            Object combined = textCtor.newInstance(originals.get(0).text + "\n\n" + translatedText);
                            Object out = annotated(java.util.Collections.singletonList(combined));
                            return out == null ? rejectFactory("BILINGUAL_ANNOTATED_CONSTRUCTOR") : out;
                        }
                    }
                    List<Object> both = new java.util.ArrayList<>();
                    for (io.github.wxmyyds.discordautotranslate.core.ContentTree.Node node
                            : originals) {
                        both.add(node.original);
                    }
                    both.add(textCtor.newInstance("\n\n"));
                    both.addAll(replaced);
                    ProjectLog.info("bilingual native tree prepared originalNodes="
                            + extracted.tree.root.children.size() + " translatedNodes=" + replaced.size());
                    replaced = both;
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    return rejectFactory("BILINGUAL_CONSTRUCTOR");
                }
            }
            Object out = annotated(replaced);
            return out == null ? rejectFactory("ANNOTATED_CONSTRUCTOR") : out;
        }

        // 2) 原始是 Primitive：直接给纯文本。
        if (ContentNodes.isPrimitive(original)) {
            Object out = primitive(bilingual ? extracted.text + "\n\n" + translated : translated);
            return out == null ? rejectFactory("PRIMITIVE_CONSTRUCTOR") : out;
        }

        // 3) 未知类型：交给渲染器会抛异常，因此坚持不替换。
        return rejectFactory("UNSUPPORTED_TYPE");
    }

    @Nullable
    private static Object rejectFactory(String reason) {
        ProjectLog.info("structurable replacement rejected reason=" + reason);
        return null;
    }
}
