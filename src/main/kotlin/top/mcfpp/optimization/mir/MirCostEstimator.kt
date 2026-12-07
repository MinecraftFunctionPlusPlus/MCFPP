package top.mcfpp.optimization.mir

import top.mcfpp.optimization.CommandCostModel

internal class MirCostEstimator(val model: CommandCostModel) {
    fun cost(instructions: List<MirInstruction>): Double {
        val hasMacros = instructions.any(::isMacro)
        return instructions.sumOf { op ->
            cost(op) + if (hasMacros && !isMacro(op) && op !is MirInstruction.Comment) model.macroFunctionCommand else 0.0
        }
    }

    private fun isMacro(op: MirInstruction) =
        op is MirInstruction.Opaque && op.isMacro || op is MirInstruction.Call && op.macroTargets != null

    fun cost(op: MirInstruction): Double = when (op) {
        is MirInstruction.Comment -> 0.0
        is MirInstruction.Execute -> maxOf(
            op.clauses.maxOfOrNull(::clauseCost) ?: model.command,
            cost(op.body),
        )
        is MirInstruction.ReturnRun -> maxOf(model.command, cost(op.body))
        is MirInstruction.Frame -> model.storage
        is MirInstruction.DataGet -> maxOf(model.command, locationCost(op.target))
        is MirInstruction.DataRemove -> maxOf(model.command, locationCost(op.target))
        is MirInstruction.DataModify -> maxOf(model.command, locationCost(op.target), sourceCost(op.source))
        is MirInstruction.Call -> if (op.macroTargets != null) macroCost(MirCodec.render(op)) else op.withClause?.let { args ->
            val source = MirCodec.callSource(args)
            maxOf(model.command, if (source == null) opaqueCost(args) else locationCost(source))
        } ?: model.command
        is MirInstruction.Opaque -> if (op.isMacro) macroCost(op.text) else opaqueCost(op.text)
        else -> model.command
    }

    private fun sourceCost(source: DataSource): Double = when (source) {
        is DataSource.From -> locationCost(source.location)
        is DataSource.StringSlice -> locationCost(source.location)
        else -> model.command
    }

    private fun clauseCost(clause: ExecuteClause): Double = when (clause) {
        is ExecuteClause.IfData -> targetCost(clause.target)
        is ExecuteClause.StoreNbt -> locationCost(clause.location)
        else -> model.command
    }

    private fun locationCost(location: MirLocation): Double = when (location) {
        is MirLocation.FrameSlot -> model.storage
        is MirLocation.Nbt -> targetCost(location.target)
        is MirLocation.Score -> model.command
    }

    private fun targetCost(target: MirLocation.NbtTarget): Double = when (target) {
        is MirLocation.NbtTarget.Storage -> model.storage
        is MirLocation.NbtTarget.Block -> model.entityNbt
        is MirLocation.NbtTarget.Entity -> entityCost(target.target)
    }

    private fun entityCost(target: String): Double =
        if (target.startsWith("@a") || target.startsWith("@p") || target.startsWith("@r") ||
            !target.startsWith('@') && !looksLikeUuid(target)) model.playerNbt else model.entityNbt

    private fun looksLikeUuid(target: String) =
        target.length == 36 && target.all { it == '-' || it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun macroCost(text: String): Double {
        val plain = MirCodec.parse(text.trimStart().drop(1)).op
        val bodyCost = if (plain is MirInstruction.Opaque && plain.isMacro) opaqueCost(plain.text) else cost(plain)
        var arguments = 0
        var cursor = 0
        while (true) {
            val start = text.indexOf("$(", cursor)
            if (start < 0) break
            val end = text.indexOf(')', start + 2)
            if (end < 0) break
            if (end > start + 2) arguments++
            cursor = end + 1
        }
        return bodyCost + model.macroBase + text.length * model.macroCharacter + arguments * model.macroArgument
    }

    private fun opaqueCost(text: String): Double {
        val tokens = MirCodec.tokenize(text)
        if (tokens.firstOrNull() == "say") return model.command
        var cost = model.command
        for (index in 1 until tokens.size) {
            if (tokens[index - 1] !in addressLeaders) continue
            when (tokens[index]) {
                "storage" -> cost = maxOf(cost, model.storage)
                "entity" -> tokens.getOrNull(index + 1)?.let { cost = maxOf(cost, entityCost(it)) }
                "block" -> cost = maxOf(cost, model.entityNbt)
            }
        }
        return cost
    }

    private val addressLeaders = setOf("data", "from", "string", "with", "result", "success", "get", "remove", "modify", "merge")
}
