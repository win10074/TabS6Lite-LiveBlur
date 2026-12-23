package com.tabs6lite.liveblur

import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Flips Zygote-preloaded / static final boolean fields (ViewRune, CoreRune, QpRune, LsRune, BasicRune)
 * across Android 13–17 using sun.misc.Unsafe / jdk.internal.misc.Unsafe with direct reflection fallback.
 */
internal class RuneFlags(
    private val runeClass: Class<*>,
    desiredValues: Map<String, Boolean>
) {

    private data class TargetField(
        val name: String,
        val field: Field,
        val original: Boolean,
        val desired: Boolean,
        val base: Any?,
        val offset: Long
    )

    private val unsafe: Any?
    private val putBooleanMethod: Method?
    private val targets: List<TargetField>
    private var changedCount = 0

    init {
        var resolvedUnsafe: Any? = null
        var staticFieldBase: Method? = null
        var staticFieldOffset: Method? = null
        var resolvedPutBoolean: Method? = null

        for (className in arrayOf("sun.misc.Unsafe", "jdk.internal.misc.Unsafe")) {
            val attempt = runCatching {
                val clazz = Class.forName(className)
                val inst = runCatching { clazz.getMethod("getUnsafe").invoke(null) }.getOrNull()
                    ?: clazz.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
                    ?: return@runCatching false
                val baseM = clazz.getMethod("staticFieldBase", Field::class.java)
                val offsetM = clazz.getMethod("staticFieldOffset", Field::class.java)
                val putM = runCatching {
                    clazz.getMethod(
                        "putBooleanVolatile",
                        Any::class.java,
                        Long::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    )
                }.getOrElse {
                    clazz.getMethod(
                        "putBoolean",
                        Any::class.java,
                        Long::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType
                    )
                }
                resolvedUnsafe = inst
                staticFieldBase = baseM
                staticFieldOffset = offsetM
                resolvedPutBoolean = putM
                true
            }.getOrDefault(false)
            if (attempt) break
        }

        unsafe = resolvedUnsafe
        putBooleanMethod = resolvedPutBoolean

        val list = mutableListOf<TargetField>()
        for ((name, desired) in desiredValues) {
            val field = runCatching { runeClass.getDeclaredField(name) }.getOrNull() ?: continue
            field.isAccessible = true
            if (field.type != Boolean::class.javaPrimitiveType || !Modifier.isStatic(field.modifiers)) {
                continue
            }
            val original = field.getBoolean(null)
            var base: Any? = null
            var offset = -1L
            if (resolvedUnsafe != null && staticFieldBase != null && staticFieldOffset != null) {
                runCatching {
                    base = staticFieldBase!!.invoke(resolvedUnsafe, field)
                    offset = (staticFieldOffset!!.invoke(resolvedUnsafe, field) as Number).toLong()
                }
            }
            list.add(TargetField(name, field, original, desired, base, offset))
        }
        targets = list
    }

    fun apply(tag: String, packageName: String, label: String) {
        if (targets.isEmpty()) return
        val summary = StringBuilder()
        for (i in targets.indices) {
            val t = targets[i]
            if (t.original != t.desired) {
                changedCount = i + 1
                write(t, t.desired)
            }
            if (summary.isNotEmpty()) summary.append(", ")
            summary.append(t.name).append('=').append(t.original).append("->").append(t.field.getBoolean(null))
        }
        XposedBridge.log("$tag [$packageName]: $label flags: $summary")
    }

    fun restore() {
        var firstError: Throwable? = null
        for (i in changedCount - 1 downTo 0) {
            val t = targets[i]
            if (t.original == t.desired) continue
            try {
                write(t, t.original)
            } catch (err: Throwable) {
                if (firstError == null) firstError = err else firstError.addSuppressed(err)
            }
        }
        changedCount = 0
        if (firstError != null) throw firstError
    }

    private fun write(target: TargetField, value: Boolean) {
        // Prefer Unsafe if staticFieldBase/Offset succeeded; otherwise use direct reflection (works on Android 13 ART).
        if (unsafe != null && putBooleanMethod != null && target.base != null && target.offset >= 0L) {
            putBooleanMethod.invoke(unsafe, target.base, target.offset, value)
        } else {
            runCatching {
                val accessFlagsField = Field::class.java.getDeclaredField("accessFlags").apply { isAccessible = true }
                val flags = accessFlagsField.getInt(target.field)
                accessFlagsField.setInt(target.field, flags and Modifier.FINAL.inv())
            }
            target.field.setBoolean(null, value)
        }
        if (target.field.getBoolean(null) != value) {
            throw IllegalStateException("${runeClass.simpleName} write verification failed for ${target.name}")
        }
    }
}
