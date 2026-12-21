/*
 * Copyright 2026 Nyandex contributors.
 *
 * Nyandex: Yandex Music patches for Morphe Patcher.
 * Licensed under the GNU General Public License v3.0; see LICENSE and NOTICE.
 */

package app.nyandex.patches.yandexmusic.misc.glow

import app.morphe.patcher.StringComparisonType
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.classDefByStrings
import app.morphe.patcher.patch.classDefForEach
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import app.nyandex.patches.yandexmusic.misc.settings.nyandexSettingsPatch
import app.nyandex.patches.yandexmusic.shared.Constants.COMPATIBILITY_YANDEX_MUSIC
import app.nyandex.patches.yandexmusic.shared.OBJECT
import app.nyandex.patches.yandexmusic.util.fieldReference
import app.nyandex.patches.yandexmusic.util.hasStringConstant
import app.nyandex.patches.yandexmusic.util.instructionsList
import app.nyandex.patches.yandexmusic.util.methodReference
import app.nyandex.patches.yandexmusic.util.stringValue
import app.nyandex.patches.yandexmusic.util.typeReference
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import java.util.logging.Logger

private val logger = Logger.getLogger("YandexMusicCoverGlow")

internal const val GLOW_EXTENSION = "extensions/cover-glow.mpe"
internal const val GLOW_HOOK = "Lapp/nyandex/extension/yandexmusic/glow/CoverGlow;"
internal const val AUDIO_TRACK = "Landroid/media/AudioTrack;"

/** The method added next to the cover carousel: the glow view first, then the carousel. */
internal const val GLOW_CAROUSEL = "nyandexCoverGlow"

/** Test tags and labels of the player's cover carousel and of its data. */
internal const val CAROUSEL_TAG = "cover_carousel"
internal const val CAROUSEL_ANIMATION = "center item"
private const val QUEUE_TO_STRING = "QueuePlayablesUiData(previousPlayable="
private const val CURRENT_LABEL = ", currentPlayable="
private const val COVER_COLOR_LABEL = ", coverColor="

/**
 * The key of the group Compose starts in `AndroidView(factory, modifier, update)`. It is a hash
 * of the function's place in the Compose sources, so it is the same in every app built with this
 * Compose version, whatever R8 names the function.
 */
internal const val ANDROID_VIEW_KEY = -1783766393

private const val BYTE_BUFFER = "Ljava/nio/ByteBuffer;"
private const val FUNCTION1 = "Lkotlin/jvm/functions/Function1;"
private const val WRITE_PARAMETERS = "$AUDIO_TRACK${BYTE_BUFFER}II"

val coverGlowPatch = patch(
    name = "Свечение обложки",
    description = "Вокруг обложки в плеере появляется свечение, которое пульсирует в такт музыке. " +
        "Отключается в «Настройках Nyandex».",
) {
    compatibleWith(COMPATIBILITY_YANDEX_MUSIC)
    category("Кастомизация")

    dependsOn(nyandexSettingsPatch)

    extendWith(GLOW_EXTENSION)

    execute {
        hookAudioTrack()
        addGlowBehindCover()
    }
}

/**
 * The player (Media3's audio sink) hands its sound to the sound card with the platform call
 * `AudioTrack.write(ByteBuffer, int, int)`. Each such call becomes a call to the extension with
 * the same registers; the extension makes the original call first and then measures what was
 * written. These are framework names, so they survive app updates.
 */
private fun hookAudioTrack() {
    val callers = mutableSetOf<String>()
    classDefForEach { classDef ->
        if (!classDef.type.startsWith("Lapp/nyandex/") && classDef.methods.any { method ->
                method.implementation != null && method.instructionsList().any { it.isAudioTrackWrite() }
            }
        ) {
            callers += classDef.type
        }
    }

    var hooked = 0
    callers.forEach { type ->
        mutableClassDefBy(type).methods.forEach { method ->
            val instructions = method.instructionsList()
            instructions.indices.filter { instructions[it].isAudioTrackWrite() }.forEach { index ->
                val smali = when (val instruction = instructions[index]) {
                    is FiveRegisterInstruction ->
                        "invoke-static {v${instruction.registerC}, v${instruction.registerD}, " +
                            "v${instruction.registerE}, v${instruction.registerF}}, $GLOW_HOOK->write($WRITE_PARAMETERS)I"
                    is RegisterRangeInstruction -> {
                        val first = instruction.startRegister
                        "invoke-static/range {v$first .. v${first + 3}}, $GLOW_HOOK->write($WRITE_PARAMETERS)I"
                    }
                    else -> throw PatchException("Unexpected AudioTrack.write call in $type")
                }
                method.replaceInstruction(index, smali)
                hooked++
            }
        }
    }
    if (hooked == 0) throw PatchException("No AudioTrack.write call was found")
    logger.info("Cover glow: $hooked AudioTrack.write calls redirected in $callers")
}

/** `invoke-virtual AudioTrack.write(ByteBuffer, int, int)`, the call without a timestamp. */
private fun Instruction.isAudioTrackWrite(): Boolean {
    if (opcode != Opcode.INVOKE_VIRTUAL && opcode != Opcode.INVOKE_VIRTUAL_RANGE) return false
    val reference = methodReference() ?: return false
    return reference.definingClass == AUDIO_TRACK && reference.name == "write" && reference.returnType == "I" &&
        reference.parameterTypes.map { it.toString() } == listOf(BYTE_BUFFER, "I", "I")
}

/**
 * The full-screen player is written in Compose. Its cover carousel is one composable function
 * `(queue, .., padding, modifier, composer, changed)`, called from the player's layout.
 *
 * A new function with the same parameters is added next to it and the layout calls that instead.
 * It emits Compose's `AndroidView` with the glow view and then the carousel. Both end up in the
 * same parent, which stacks its children, so the view lies under the carousel and is drawn before
 * it: behind the cover, above the player's background. The view gets the carousel's modifier, so
 * it moves and fades with the cover when the player opens and closes.
 *
 * The carousel also calls itself from its own recomposition lambda. That call stays: it repeats
 * the carousel alone, in the carousel's own group.
 */
private fun addGlowBehindCover() {
    val carouselClass = classDefByStrings(CAROUSEL_TAG, StringComparisonType.EQUALS)
        .filter { classDef -> classDef.methods.any { it.isCarousel() } }
        .singleOrNull() ?: throw PatchException("The cover carousel was not found")
    val carousel = carouselClass.methods.single { it.isCarousel() }
    val types = carousel.parameterTypes.map { it.toString() }
    val owner = carouselClass.type
    val signature = "$owner->${carousel.name}(${types.joinToString("")})V"

    // (queue, .., padding, .., modifier, composer, changed)
    if (types.size < 5 || types.last() != "I" || types.count { it == "F" } != 1 || types.any { it == "J" || it == "D" }) {
        throw PatchException("Unexpected cover carousel: $signature")
    }
    val composer = types[types.lastIndex - 1]
    val modifier = types[types.lastIndex - 2]
    val queue = types.indexOfFirst { type ->
        type.startsWith("L") && classDefBy(type).hasStringConstant(QUEUE_TO_STRING)
    }
    if (queue < 0) throw PatchException("The cover carousel does not take the queue: $signature")
    val padding = types.indexOf("F")

    // The colour of the current cover: queue.currentPlayable.coverColor, a boxed Compose colour.
    val current = classDefBy(types[queue]).fieldPrintedAfter(CURRENT_LABEL)
    val coverColor = classDefBy(current.type).fieldPrintedAfter(COVER_COLOR_LABEL)
    val readColor = if (coverColor.type == "J") {
        "iget-wide v0, v2, ${coverColor.smali()}"
    } else {
        val value = classDefBy(coverColor.type).fields
            .filter { !AccessFlags.STATIC.isSet(it.accessFlags) }
            .singleOrNull()
            ?.takeIf { it.type == "J" }
            ?: throw PatchException("${coverColor.type} is not a boxed colour")
        """
            iget-object v2, v2, ${coverColor.smali()}
            if-eqz v2, :bind
            iget-wide v0, v2, ${coverColor.type}->${value.name}:J
        """.trimIndent()
    }

    val androidView = findAndroidView(composer, modifier)
    // Its arguments go to v4..v9 in the order R8 left them in; both functions are the same proxy
    // and both numbers are 0 ("nothing known about the arguments", "no defaults").
    val viewArguments = androidView.parameterTypes.map { it.toString() }.mapIndexed { index, type ->
        val register = "v${4 + index}"
        when (type) {
            "I" -> "const/4 $register, 0x0"
            composer -> "move-object/from16 $register, p${types.lastIndex - 1}"
            modifier -> "move-object/from16 $register, p${types.lastIndex - 2}"
            else -> "move-object $register, v2"
        }
    }.joinToString("\n")
    val viewSignature = "${androidView.definingClass}->${androidView.name}" +
        "(${androidView.parameterTypes.joinToString("")})V"

    val locals = 10
    val wrapper = ImmutableMethod(
        owner,
        GLOW_CAROUSEL,
        types.map { ImmutableMethodParameter(it, null, null) },
        "V",
        AccessFlags.PUBLIC.value or AccessFlags.STATIC.value or AccessFlags.FINAL.value,
        null,
        null,
        MutableMethodImplementation(locals + types.size),
    ).toMutable()
    // One addInstructions call: the labels are resolved together.
    wrapper.addInstructions(
        0,
        """
            const-wide/16 v0, 0x0
            move-object/from16 v2, p$queue
            iget-object v2, v2, ${current.smali()}
            if-eqz v2, :bind
        """.trimIndent() + "\n" + readColor + "\n" + """
            :bind
            move/from16 v3, p$padding
            invoke-static {v0, v1, v3}, $GLOW_HOOK->bind(JF)$OBJECT
            move-result-object v2
            if-eqz v2, :carousel
            check-cast v2, $FUNCTION1
        """.trimIndent() + "\n" + viewArguments + "\n" + """
            invoke-static/range {v4 .. v9}, $viewSignature
            :carousel
            invoke-static/range {p0 .. p${types.lastIndex}}, $signature
            return-void
        """.trimIndent(),
    )

    // The carousel's own lambdas (its recomposition) keep calling the carousel.
    val ownLambdas = carousel.instructionsList()
        .filter { it.opcode == Opcode.NEW_INSTANCE }
        .mapNotNull { it.typeReference() }
        .toSet()
    val callers = mutableSetOf<String>()
    classDefForEach { classDef ->
        if (classDef.type !in ownLambdas && classDef.type != owner && !classDef.type.startsWith("Lapp/nyandex/") &&
            classDef.methods.any { method ->
                method.implementation != null && method.instructionsList().any { it.calls(carousel) }
            }
        ) {
            callers += classDef.type
        }
    }
    var redirected = 0
    callers.forEach { type ->
        mutableClassDefBy(type).methods.forEach { method ->
            val instructions = method.instructionsList()
            instructions.indices.filter { instructions[it].calls(carousel) }.forEach { index ->
                val instruction = instructions[index] as? RegisterRangeInstruction
                    ?: throw PatchException("Unexpected call of the cover carousel in $type")
                val first = instruction.startRegister
                method.replaceInstruction(
                    index,
                    "invoke-static/range {v$first .. v${first + types.lastIndex}}, " +
                        "$owner->$GLOW_CAROUSEL(${types.joinToString("")})V",
                )
                redirected++
            }
        }
    }
    if (redirected == 0) throw PatchException("Nothing calls the cover carousel $signature")

    mutableClassDefBy(owner).methods.add(wrapper)
    logger.info("Cover glow: view added before $signature ($redirected call in $callers), AndroidView is $viewSignature")
}

/** The carousel composable: the only static method with the carousel's test tag and animation label. */
private fun Method.isCarousel() =
    AccessFlags.STATIC.isSet(accessFlags) && returnType == "V" && implementation != null &&
        hasStringConstant(CAROUSEL_TAG) && hasStringConstant(CAROUSEL_ANIMATION)

private fun Instruction.calls(method: Method): Boolean {
    if (opcode != Opcode.INVOKE_STATIC && opcode != Opcode.INVOKE_STATIC_RANGE) return false
    val reference = methodReference() ?: return false
    return reference.definingClass == method.definingClass && reference.name == method.name &&
        reference.returnType == method.returnType &&
        reference.parameterTypes.map { it.toString() } == method.parameterTypes.map { it.toString() }
}

/**
 * Compose's `AndroidView(factory, modifier, update)` after R8: a static function of two numbers,
 * the composer, a modifier and two functions, in any order, that starts the group [ANDROID_VIEW_KEY].
 */
private fun findAndroidView(composer: String, modifier: String): Method {
    val expected = listOf("I", "I", composer, modifier, FUNCTION1, FUNCTION1).sorted()
    val found = mutableListOf<Method>()
    classDefForEach { classDef ->
        classDef.methods.forEach { method ->
            if (AccessFlags.STATIC.isSet(method.accessFlags) && method.returnType == "V" &&
                method.parameterTypes.size == expected.size &&
                method.parameterTypes.map { it.toString() }.sorted() == expected &&
                method.implementation != null &&
                method.instructionsList().any { (it as? NarrowLiteralInstruction)?.narrowLiteral == ANDROID_VIEW_KEY }
            ) {
                found += method
            }
        }
    }
    return found.singleOrNull()
        ?: throw PatchException("Expected one AndroidView function, found ${found.map { it.definingClass + it.name }}")
}

/**
 * The field of this class that its `toString()` prints right after the literal [label]. Data
 * classes keep these literals although R8 renames their fields.
 */
private fun ClassDef.fieldPrintedAfter(label: String): FieldReference {
    val instructions = methods
        .singleOrNull { it.name == "toString" && it.parameterTypes.isEmpty() }
        ?.instructionsList()
        .orEmpty()
    val labelIndex = instructions.indexOfFirst { it.stringValue() == label }
    if (labelIndex < 0) throw PatchException("$type.toString() does not print '$label'")
    return instructions
        .drop(labelIndex + 1)
        .takeWhile { it.stringValue() == null }
        .firstNotNullOfOrNull { it.fieldReference() }
        ?.takeIf { it.definingClass == type }
        ?: throw PatchException("$type.toString() does not print a field after '$label'")
}

private fun FieldReference.smali() = "$definingClass->$name:$type"
