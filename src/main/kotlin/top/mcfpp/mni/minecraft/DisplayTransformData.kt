package top.mcfpp.mni.minecraft

import top.mcfpp.analysis.StorageAccess
import top.mcfpp.annotations.MNIAccessor
import top.mcfpp.annotations.MNIMutator
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.PropertyVar
import top.mcfpp.core.lang.entity.EntityPropertyView
import top.mcfpp.core.lang.entity.VanillaFloatEncoding
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.core.lang.ref.EntityNbtEncoding
import top.mcfpp.core.lang.ref.EntityNbtField
import top.mcfpp.mni.NativeCallContext
import top.mcfpp.mni.annotation.NoExternalWrites
import top.mcfpp.model.Member
import top.mcfpp.model.function.Function
import top.mcfpp.nbt.tags.collection.ListTag
import top.mcfpp.nbt.tags.primitive.FloatTag
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPNBTRefType
import top.mcfpp.type.MCFPPNBTType

/** Maps the declared transform views to Minecraft's flat lists of float components. */
@NoExternalWrites
object DisplayTransformData {
    private val axes = listOf("x", "y", "z", "w")

    @JvmStatic @MNIAccessor("x")
    fun getX(context: NativeCallContext) = component(context, 0)

    @JvmStatic @MNIAccessor("y")
    fun getY(context: NativeCallContext) = component(context, 1)

    @JvmStatic @MNIAccessor("z")
    fun getZ(context: NativeCallContext) = component(context, 2)

    @JvmStatic @MNIAccessor("w")
    fun getW(context: NativeCallContext) = component(context, 3)

    @JvmStatic @MNIAccessor("scale")
    fun getScale(context: NativeCallContext) = subview(context, "scale")

    @JvmStatic @MNIAccessor("leftRotation")
    fun getLeftRotation(context: NativeCallContext) = subview(context, "left_rotation")

    @JvmStatic @MNIAccessor("rightRotation")
    fun getRightRotation(context: NativeCallContext) = subview(context, "right_rotation")

    @JvmStatic @MNIMutator("scale")
    fun setScale(context: NativeCallContext) = writeVector(context, "scale", 3)

    @JvmStatic @MNIMutator("leftRotation")
    fun setLeftRotation(context: NativeCallContext) = writeVector(context, "left_rotation", 4)

    @JvmStatic @MNIMutator("rightRotation")
    fun setRightRotation(context: NativeCallContext) = writeVector(context, "right_rotation", 4)

    private fun component(context: NativeCallContext, index: Int) = context.withAdapters { receiver, _ ->
        val view = receiver as EntityPropertyView
        val list = if (view.path == "transformation") "${view.path}.translation" else view.path
        val default = if (list.endsWith(".scale") || index == 3) 1f else 0f
        context.publishReferenceProperty(EntityNbtField.bind(view.target, context.declaredReturnType as MCFPPNBTRefType,
            axes[index], "$list[$index]", FloatTag(default), EntityNbtEncoding.FLOAT))
    }

    private fun subview(context: NativeCallContext, name: String) = context.withAdapters { receiver, _ ->
        context.publishPropertyView(child(context, receiver as EntityPropertyView, name))
    }

    private fun child(context: NativeCallContext, receiver: EntityPropertyView, name: String) =
        EntityPropertyView(receiver.target, "${receiver.path}.$name", context.declaredReturnType as MCFPPDataTemplateType)

    private fun writeVector(context: NativeCallContext, name: String, size: Int) = context.withAdapters { receiver, arguments ->
        val view = child(context, receiver as EntityPropertyView, name)
        val source = arguments.single()
        val path = StorageAccess.ensure(NBTBasedData()).path
        Function.addCommand(Commands.dataSetValue(path, ListTag().apply { repeat(size) { add(FloatTag(0f)) } }))
        for (index in 0 until size) {
            val member = requireNotNull(source.getMemberVar(axes[index], Member.AccessModifier.PUBLIC).candidate)
            val value = if (member is PropertyVar) member.get() else member
            StorageAccess.encodeTo(path.intIndex(index), VanillaFloatEncoding.encode(value))
        }
        val address = EntityNbtField.bind(view.target, MCFPPNBTRefType(MCFPPNBTType.NBT), name, view.path)
        val write = Commands.tempFunction("display_vector_write", Function.currFunction) {
            Function.addCommand(Command("data modify entity @s").build(view.path).build("set from").build(path.toCommandPart()))
        }.first
        EntityNbtField.emit(address) { target -> Command("execute as").build(target).build("run").build(write) }
        context.publishPropertyView(view)
    }
}
