package top.mcfpp.core.lang

import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.command.Command
import top.mcfpp.command.ScoreComparison
import top.mcfpp.core.lang.nbt.NBTBasedData
import top.mcfpp.core.lang.obj.EnumVar
import top.mcfpp.lib.SbObject
import top.mcfpp.model.FieldContainer
import top.mcfpp.model.function.Function
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPNBTType
import top.mcfpp.type.MCFPPType
import top.mcfpp.util.LogProcessor
import top.mcfpp.util.TempPool

/** Int is a typed access. Constants and live score locations share the same Place protocol. */
open class MCInt : MCNumber<Int>, OnScoreboard {
    override var type: MCFPPType = MCFPPBaseType.Int
    constructor(identifier: String = TempPool.getVarIdentify()) : super(identifier)
    constructor(curr: FieldContainer, identifier: String = TempPool.getVarIdentify()) : super(curr, identifier)
    constructor(other: MCInt) : super(other)
    constructor(value: Int, identifier: String = TempPool.getVarIdentify()) : this(identifier) {
        StorageAccess.initializeLiteral(this, CompilerValue.Integral(value.toLong()))
    }
    constructor(curr: FieldContainer, value: Int, identifier: String = TempPool.getVarIdentify()) : this(curr, identifier) {
        StorageAccess.initializeLiteral(this, CompilerValue.Integral(value.toLong()))
    }
    constructor(other: MCInt, value: Int) : this(value, other.identifier)
    constructor(other: EnumVar) : this(other.asIntVar())
    val value: Int get() = ((StorageAccess.snapshot(this) as? CompilerValue.Typed)?.payload as? CompilerValue.Integral)
        ?.value?.toInt() ?: error("Int Place has no complete value")
    override fun setObj(sbObject: SbObject): MCInt { this.sbObject = sbObject; return this }
    override fun clone() = MCInt(this)
    override fun doAssignedBy(b: Var<*>): MCInt {
        if (b.type != type) { LogProcessor.error("Cannot assign ${b.type} to int"); isError = true; return this }
        StorageAccess.write(this, b)
        return this
    }
    override fun assignCommand(a: MCNumber<*>): MCInt = doAssignedBy(a)
    override fun explicitCast(type: MCFPPType): Var<*> = StorageAccess.view(this, type)
    override fun canExplicitCast(type: MCFPPType): Boolean = true
    override fun implicitCast(type: MCFPPType): Var<*> = if ((this.type == MCFPPBaseType.Int ||
            (this.type as? top.mcfpp.type.MCFPPLiteralType)?.primitive == MCFPPBaseType.Int) && type == MCFPPBaseType.Float)
        top.mcfpp.backend.NumericConversions.promoteToFloat(StorageAccess.primitiveView(this) as MCInt) else super.implicitCast(type)
    private fun immediate(value: CompilerValue?): Int? = if (symbol?.forceRuntime == true) null
        else (value as? CompilerValue.Integral)?.value?.toInt()

    private fun arithmetic(other: Var<*>, operation: String): Var<*> {
        if (other !is MCInt || other.type != MCFPPBaseType.Int) { LogProcessor.error("Int arithmetic requires int operands"); return UnknownVar(identifier) }
        val a = (StorageAccess.snapshot(this) as? CompilerValue.Typed)?.payload
        val b = (StorageAccess.snapshot(other) as? CompilerValue.Typed)?.payload
        if (symbol?.forceRuntime != true && other.symbol?.forceRuntime != true && a != null && b != null) PrimitiveEvaluation.binary(operation, a, b)?.let { return StorageAccess.literal(type, it) }
        var operand = this
        val offset = if (Project.config.optimization.enabled(PassIds.COPIES) && operation in setOf("+", "-")) {
            val right = other.immediate(b)
            if (right != null) if (operation == "-") -right.toLong() else right.toLong()
            else if (operation == "+") immediate(a)?.toLong()?.also { operand = other }
            else null
        } else null
        val delta = offset?.takeIf { it in -Int.MAX_VALUE.toLong()..Int.MAX_VALUE.toLong() }
        val left = StorageAccess.intRegister(if (delta != null) operand else this)
        val result = MCInt().apply { isTemp = true; setObj(SbObject.MCFPP_TEMP) }
        val destination = StorageLayout.Scoreboard(result.name, result.sbObject.toString())
        Function.addCommand(Command("scoreboard players operation ${destination.player} ${destination.objective} = ${left.player} ${left.objective}"))
        if (delta == null) {
            val right = StorageAccess.intRegister(other)
            Function.addCommand("scoreboard players operation ${destination.player} ${destination.objective} $operation= ${right.player} ${right.objective}")
        } else if (delta != 0L) {
            val action = if (delta < 0) "remove" else "add"
            Function.addCommand("scoreboard players $action ${destination.player} ${destination.objective} ${kotlin.math.abs(delta)}")
        }
        return StorageAccess.publishScore(result, destination)
    }
    override fun plus(a: Var<*>) = arithmetic(a, "+")
    override fun minus(a: Var<*>) = arithmetic(a, "-")
    override fun times(a: Var<*>) = arithmetic(a, "*")
    override fun div(a: Var<*>) = arithmetic(a, "/")
    override fun rem(a: Var<*>) = arithmetic(a, "%")
    private fun comparison(other: Var<*>, operation: String): Var<*> {
        if (other !is MCInt || other.type != MCFPPBaseType.Int) { LogProcessor.error("Int comparison requires int operands"); return UnknownVar(identifier) }
        val a = (StorageAccess.snapshot(this) as? CompilerValue.Typed)?.payload
        val b = (StorageAccess.snapshot(other) as? CompilerValue.Typed)?.payload
        if (symbol?.forceRuntime != true && other.symbol?.forceRuntime != true && a != null && b != null) PrimitiveEvaluation.binary(operation, a, b)?.let { return StorageAccess.literal(MCFPPBaseType.Bool, it) }
        fun score(value: MCInt): String = StorageAccess.intRegister(value).let { "${it.player} ${it.objective}" }
        val literal = if (Project.config.optimization.enabled(PassIds.COPIES)) {
            other.immediate(b)?.let { ScoreComparison.againstLiteral(operation, it) { score(this) } }
                ?: immediate(a)?.let { ScoreComparison.againstLiteral(operation, it, literalOnLeft = true) { score(other) } }
        } else null
        val condition = literal ?: ScoreComparison.between(score(this), score(other), operation)
        if (!Project.config.debugInfo && Project.config.optimization.enabled(PassIds.CONTROL))
            return top.mcfpp.core.lang.bool.DirectConditionBool(condition)
        val result = top.mcfpp.core.lang.bool.ScoreBool()
        // A terminal execute condition is legal in Minecraft, but the supported DSB
        // execution path requires an explicit run. Clear every evaluation, including false.
        Function.addCommand("scoreboard players set ${result.name} ${result.boolObject} 0")
        Function.addCommand("execute $condition run scoreboard players set ${result.name} ${result.boolObject} 1")
        return StorageAccess.publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.toString()))
    }
    override fun isBigger(a: Var<*>) = comparison(a, ">")
    override fun isSmaller(a: Var<*>) = comparison(a, "<")
    override fun isSmallerOrEqual(a: Var<*>) = comparison(a, "<=")
    override fun isBiggerOrEqual(a: Var<*>) = comparison(a, ">=")
    override fun isEqual(a: Var<*>) = comparison(a, "==")
    override fun isNotEqual(a: Var<*>) = comparison(a, "!=")
    override fun inRange(a: Var<*>): Var<*> {
        if (a !is RangeVar || !a.isIntRange()) { LogProcessor.error("Int membership requires an int range"); return UnknownVar(identifier) }
        val register = StorageAccess.intRegister(this)
        val result = top.mcfpp.core.lang.bool.ScoreBool()
        Function.addCommands(Command("execute store success score ${result.name} ${result.boolObject} if score ${register.player} ${register.objective} matches").build(a.toCommandPart()).buildMacroFunction())
        return StorageAccess.publishBoolean(result, StorageLayout.Scoreboard(result.name, result.boolObject.toString()))
    }
    override fun getTempVar(): MCInt = StorageAccess.capture(this) as MCInt
    override fun storeToStack() { StorageAccess.materialize(this) }
    override fun getFromStack() {
        val score = StorageAccess.intRegister(this)
        name = score.player
    }
    override fun toNBTVar(): NBTBasedData = StorageAccess.view(this, MCFPPNBTType.NBT, diagnose = false) as NBTBasedData
}
