package top.mcfpp.analysis

import top.mcfpp.Project
import top.mcfpp.backend.NbtEncoding
import top.mcfpp.command.Command
import top.mcfpp.command.Commands
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.bool.ScoreBool
import top.mcfpp.core.lang.obj.EnumVar
import top.mcfpp.lib.MemberPath
import top.mcfpp.lib.StorageSource
import top.mcfpp.lib.NBTPath
import top.mcfpp.nbt.tags.Tag
import top.mcfpp.nbt.tags.CompoundTag
import top.mcfpp.optimization.PassIds
import top.mcfpp.util.TempPool

internal object StorageComparisons {
    fun compareNbt(left: Var<*>, right: Var<*>, negate: Boolean): Var<*> {
        val leftTag = StorageAccess.constantEncoding(left)
        val rightTag = StorageAccess.constantEncoding(right)
        if (leftTag != null && rightTag != null) return ScoreBool((leftTag == rightTag) != negate)
        if (left is EnumVar && right is EnumVar && left.type == right.type &&
            !Project.config.debugInfo && Project.config.optimization.enabled(PassIds.COMMANDS)) {
            if (rightTag != null) compareEnumMember(left, rightTag, negate)?.let { return it }
            if (leftTag != null) compareEnumMember(right, leftTag, negate)?.let { return it }
        }

        val probe = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
        val other = NBTPath.stack.intIndex(0).memberIndex(TempPool.getVarIdentify())
        StorageAccess.encodeTo(probe, left)
        StorageAccess.encodeTo(other, right)
        val changed = ScoreBool()
        // A complete tag comparison preserves the tag kind as well as the payload.
        StoragePathEncoding.emit(Command("execute store success score ${changed.name} ${changed.boolObject} run")
            .build(Commands.dataSetFrom(probe, other)))
        StorageAccess.publishBoolean(changed, StorageLayout.Scoreboard(changed.name, changed.boolObject.toString()))
        return if (negate) changed else changed.negation()
    }

    private fun compareEnumMember(enum: EnumVar, member: Tag<*>, negate: Boolean): Var<*>? {
        // Enum storage contains the declared NBT binding. A scalar pattern tests it exactly.
        if (member.value !is Number && member.value !is String) return null
        val binding = StorageAccess.ensure(enum)
        if (binding.path.source !is StorageSource || binding.path.pathList.isEmpty() || binding.path.pathToCommandPart().isMacro ||
            binding.view != null || !binding.trustConstants || StorageAccess.actualType(enum) != enum.type) return null
        val key = (binding.path.pathList.last() as? MemberPath)?.value ?: return null
        val name = ((StorageAccess.snapshot(key) as? CompilerValue.Typed)?.payload as? CompilerValue.Text)?.value ?: return null
        val parent = binding.path.parent()?.takeIf { it.pathList.lastOrNull() is MemberPath } ?: return null
        StorageAccess.materialize(enum)
        val condition = if (negate) "unless" else "if"
        val selector = NbtEncoding.snbt(CompoundTag(name to member))
        return top.mcfpp.core.lang.bool.DirectConditionBool("$condition data ${parent.toCommandPart()}$selector")
    }
}
