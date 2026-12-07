package top.mcfpp.mni.minecraft

import top.mcfpp.annotations.MNIAccessor
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.core.lang.entity.EntityPropertyView
import top.mcfpp.core.lang.ref.EntityNbtEncoding
import top.mcfpp.core.lang.ref.EntityNbtEncoding.*
import top.mcfpp.core.lang.ref.EntityNbtField
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.mni.annotation.NoExternalWrites
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.*
import top.mcfpp.type.MCFPPNBTRefType
import top.mcfpp.type.MCFPPDataTemplateType

/** Exposes the Minecraft address for each property declared by the Display templates. */
@NoExternalWrites
object DisplayData {
    @JvmStatic @MNIAccessor("transform")
    fun getTransform(context: NativeCallContext) = context.withAdapters { receiver, _ ->
        val target = StorageAccess.capture(receiver)
        if (!target.isError)
            context.publishPropertyView(EntityPropertyView(target, "transformation", context.declaredReturnType as MCFPPDataTemplateType))
    }

    @JvmStatic @MNIAccessor("billboard")
    fun getBillboard(context: NativeCallContext) =
        property(context, "billboard", "billboard", StringTag("fixed"), ENUM)

    @JvmStatic @MNIAccessor("brightness")
    fun getBrightness(context: NativeCallContext) =
        property(context, "brightness", "brightness", null, DIRECT, removeOnNull = true)

    @JvmStatic @MNIAccessor("viewRange")
    fun getViewRange(context: NativeCallContext) =
        property(context, "viewRange", "view_range", FloatTag(1f), FLOAT)

    @JvmStatic @MNIAccessor("shadowRadius")
    fun getShadowRadius(context: NativeCallContext) =
        property(context, "shadowRadius", "shadow_radius", FloatTag(0f), FLOAT)

    @JvmStatic @MNIAccessor("shadowStrength")
    fun getShadowStrength(context: NativeCallContext) =
        property(context, "shadowStrength", "shadow_strength", FloatTag(1f), FLOAT)

    @JvmStatic @MNIAccessor("width")
    fun getWidth(context: NativeCallContext) =
        property(context, "width", "width", FloatTag(0f), FLOAT)

    @JvmStatic @MNIAccessor("height")
    fun getHeight(context: NativeCallContext) =
        property(context, "height", "height", FloatTag(0f), FLOAT)

    @JvmStatic @MNIAccessor("glowColorOverride")
    fun getGlowColorOverride(context: NativeCallContext) =
        property(context, "glowColorOverride", "glow_color_override", IntTag(-1))

    @JvmStatic @MNIAccessor("interpolationDuration")
    fun getInterpolationDuration(context: NativeCallContext) =
        property(context, "interpolationDuration", "interpolation_duration", IntTag(0))

    @JvmStatic @MNIAccessor("teleportDuration")
    fun getTeleportDuration(context: NativeCallContext) =
        property(context, "teleportDuration", "teleport_duration", IntTag(0))

    @JvmStatic @MNIAccessor("startInterpolation")
    fun getStartInterpolation(context: NativeCallContext) =
        property(context, "startInterpolation", "start_interpolation", null, DIRECT, writeOnly = true)

    @JvmStatic @MNIAccessor("blockState")
    fun getBlockState(context: NativeCallContext) =
        property(context, "blockState", "block_state", CompoundTag("Name" to "minecraft:air"), BLOCK_STATE)

    @JvmStatic @MNIAccessor("item")
    fun getItem(context: NativeCallContext) =
        property(context, "item", "item", CompoundTag("id" to "minecraft:air", "count" to 0), ITEM_STACK)

    @JvmStatic @MNIAccessor("itemDisplayMode")
    fun getItemDisplayMode(context: NativeCallContext) =
        property(context, "itemDisplayMode", "item_display", StringTag("none"), ENUM)

    @JvmStatic @MNIAccessor("text")
    fun getText(context: NativeCallContext) = property(context, "text", "text", ListTag(), TEXT)

    @JvmStatic @MNIAccessor("lineWidth")
    fun getLineWidth(context: NativeCallContext) =
        property(context, "lineWidth", "line_width", IntTag(200))

    @JvmStatic @MNIAccessor("textOpacity")
    fun getTextOpacity(context: NativeCallContext) =
        property(context, "textOpacity", "text_opacity", ByteTag(-1), UNSIGNED_BYTE)

    @JvmStatic @MNIAccessor("background")
    fun getBackground(context: NativeCallContext) =
        property(context, "background", "background", IntTag(0x40000000))

    @JvmStatic @MNIAccessor("defaultBackground")
    fun getDefaultBackground(context: NativeCallContext) =
        property(context, "defaultBackground", "default_background", ByteTag(0))

    @JvmStatic @MNIAccessor("shadow")
    fun getShadow(context: NativeCallContext) =
        property(context, "shadow", "shadow", ByteTag(0))

    @JvmStatic @MNIAccessor("seeThrough")
    fun getSeeThrough(context: NativeCallContext) =
        property(context, "seeThrough", "see_through", ByteTag(0))

    @JvmStatic @MNIAccessor("alignment")
    fun getAlignment(context: NativeCallContext) =
        property(context, "alignment", "alignment", StringTag("center"), ENUM)

    private fun property(context: NativeCallContext, name: String, path: String, defaultValue: Tag<*>?,
                         encoding: EntityNbtEncoding = DIRECT, removeOnNull: Boolean = false,
                         writeOnly: Boolean = false) = context.withAdapters { receiver, _ ->
        val reference = EntityNbtField.bind(receiver, context.declaredReturnType as MCFPPNBTRefType, name, path,
            defaultValue, encoding, removeOnNull, writeOnly)
        context.publishReferenceProperty(reference)
    }
}
