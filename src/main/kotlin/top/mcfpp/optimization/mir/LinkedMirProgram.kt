package top.mcfpp.optimization.mir

import com.alibaba.fastjson2.JSON
import com.alibaba.fastjson2.JSONObject
import top.mcfpp.command.Command
import top.mcfpp.command.CommandTag
import top.mcfpp.command.FloatProviders
import top.mcfpp.command.TargetCapabilities
import top.mcfpp.io.DatapackLinker
import top.mcfpp.model.function.Function
import top.mcfpp.model.function.NoStackFunction
import top.mcfpp.optimization.OptimizationConfig
import top.mcfpp.optimization.OptimizationPipeline
import top.mcfpp.optimization.PassIds
import top.mcfpp.type.MCFPPBaseType

/** The compiler and pack linker share this representation for commands and resource references. */
internal class LinkedMirProgram private constructor(
    resources: Map<String, Resource>,
) {
    sealed interface Resource {
        fun encode(): ByteArray

        class FunctionBody(
            val body: List<MirStatement>,
            val endsWithNewline: Boolean,
            private val original: ByteArray? = null,
        ) : Resource {
            internal val references by lazy { functionReferences(body) }
            fun render(): String = body.joinToString("\n", postfix = if (endsWithNewline && body.isNotEmpty()) "\n" else "", transform = MirCodec::render)
            override fun encode() = original ?: render().encodeToByteArray()
        }

        class Json(val value: Any?, private val original: ByteArray? = null, private val source: String? = null) : Resource {
            val references by lazy { MirJsonInspectors.references(value) }
            override fun encode(): ByteArray = original ?: source?.encodeToByteArray() ?: JSON.toJSONBytes(value)
        }

        class Binary(private val bytes: ByteArray) : Resource {
            override fun encode() = bytes
        }
    }

    /** Command identity retains provenance and allows hooks to append or edit commands between phases. */
    class Lowering {
        private val functions = java.util.IdentityHashMap<Function, Resource.FunctionBody>()
        private val macros = mutableMapOf<String, Resource.FunctionBody>()
        private val resources = mutableMapOf<String, MutableList<Pair<ByteArray, Resource>>>()
        private val json = mutableMapOf<String, Resource.Json>()

        fun lower(command: Command): MirStatement = command.toMirStatement()

        fun publish(statement: MirStatement): Command = statement.comment ?: Command(statement)

        fun function(function: Function): Resource.FunctionBody {
            val body = function.commands.flatMap { command ->
                val statement = lower(command)
                val line = MirCodec.render(statement)
                if ('\n' !in line && '\r' !in line) listOf(statement)
                else line.lines().map { MirCodec.parse(it, statement.tags, sources = statement.sources) }
            }
            val previous = functions[function]
            if (previous != null && previous.body.sameStatements(body)) return previous
            return Resource.FunctionBody(body, true).also { functions[function] = it }
        }

        fun macro(text: String): Resource.FunctionBody = macros.getOrPut(text) { parseBody(text) }

        fun publishMacro(body: Resource.FunctionBody): String = body.render().also { macros[it] = body }

        fun resource(path: String, bytes: ByteArray): Resource {
            val versions = resources.getOrPut(path) { mutableListOf() }
            versions.firstOrNull { it.first.contentEquals(bytes) }?.let { return it.second }
            return decode(path, bytes).also { versions.add(bytes to it) }
        }

        fun json(text: String): Resource.Json = json.getOrPut(text) {
            Resource.Json(MirJsonInspectors.parse(text), source = text)
        }
    }

    private val files = resources.toMutableMap()
    private val paths = files.keys.mapNotNull { path -> functionId(path)?.let { it to path } }.toMap()
    private val functions = paths.mapNotNull { (id, path) ->
        (files[path] as? Resource.FunctionBody)?.let { id to it.body }
    }.toMap(linkedMapOf())
    val bodies: Map<String, List<MirStatement>> get() = functions
    val ids: Set<String> get() = functions.keys
    private var index: MirAnalysis? = null
    val analysis: MirAnalysis get() = index ?: MirAnalysis(bodies, decodedResources = files.mapNotNull { (path, resource) ->
        if (resource is Resource.Json) "data/$path" to resource else null
    }.toMap()).also { index = it }

    fun json(path: String) = (files[path] as? Resource.Json)?.value

    fun replace(id: String, body: List<MirStatement>) {
        if (functions[id]?.sameStatements(body) == true) return
        val path = paths.getValue(id)
        val current = files.getValue(path) as Resource.FunctionBody
        files[path] = Resource.FunctionBody(body, current.endsWithNewline)
        functions[id] = body
        index?.replace(id, body)
    }

    fun replaceAll(bodies: Map<String, List<MirStatement>>) = bodies.forEach(::replace)

    fun remove(id: String) {
        val path = paths[id] ?: return
        files.remove(path)
        functions.remove(id)
        index?.replace(id, null)
    }

    fun retain(paths: Set<String>) {
        (files.keys - paths).forEach { path ->
            functionId(path)?.let(::remove)
            files.remove(path)
        }
        // Resource facts apply to the retained program.
        index = null
    }

    fun resource(path: String): Resource? = files[path]

    /** Keep the historically conservative resource edges, including custom resource payloads. */
    fun resolve(roots: Map<String, String>): DatapackLinker.Plan {
        val byId = files.keys.groupBy(::resourceId)
        val dynamicTargets = mutableMapOf<Pair<String, String>, List<String>>()
        val retained = linkedMapOf<String, String>()
        val pending = ArrayDeque(roots.toList())
        while (pending.isNotEmpty()) {
            val (path, reason) = pending.removeFirst()
            val resource = files[path] ?: continue
            if (retained.putIfAbsent(path, reason) != null) continue
            fun reference(target: String) {
                byId[target].orEmpty().forEach { pending.add(it to "referenced by $path") }
            }
            fun defaultNamespace(target: String) {
                if (':' !in target && "$(" !in target) {
                    if (target.startsWith('#')) reference("#minecraft:${target.drop(1)}")
                    else reference("minecraft:$target")
                }
            }
            when (resource) {
                is Resource.FunctionBody -> for (edge in resource.references) when (edge) {
                    is FunctionReference.Named -> reference(edge.name)
                    is FunctionReference.Dynamic -> dynamicTargets.getOrPut(edge.prefix to edge.suffix) {
                        paths.filter { (id, file) -> id.startsWith(edge.prefix) && id.endsWith(edge.suffix) && file in files }
                            .values.toList()
                    }.forEach { pending.add(it to "dynamic function target in $path") }
                }
                is Resource.Json -> {
                    if ("/tags/function/" in path || "/tags/functions/" in path) {
                        for (value in (resource.value as? JSONObject)?.getJSONArray("values").orEmpty()) {
                            val target = if (value is JSONObject) value.getString("id") else value as? String
                            if (target != null) defaultNamespace(target)
                        }
                    }
                    resource.references.strings.forEach { line -> visitResourceNames(line, ::reference) }
                }
                is Resource.Binary -> Unit
            }
        }
        return DatapackLinker.Plan(retained, files.keys - retained.keys)
    }

    fun optimize(
        writable: Set<String>,
        localFunctions: Set<String>,
        functions: List<Function>,
        load: String?,
        config: OptimizationConfig,
        privateHelpers: Set<String> = emptySet(),
        externalFunctions: Set<String> = emptySet(),
        exportedEntrypoints: Set<String> = emptySet(),
    ) {
        if (load in writable && config.enabled(PassIds.COPIES)) MirScoreLiteralPooling.run(this, writable, load!!)
        val local = writable.intersect(localFunctions)
        if (FloatProviders.enabled && config.enabled(PassIds.COPIES) && config.enabled(PassIds.PROVIDERS)) {
            val callbacks = mutableSetOf<String>()
            val parameters = mutableMapOf<String, Set<String>>()
            for (function in functions) {
                val id = function.namespaceID.toString()
                if (id !in local) continue
                if (function.isDerivedImplementation && function.identifier.startsWith("lambda_")) callbacks.add(id)
                if (function.optimizedStaticFrame != null) {
                    val fields = function.normalParams.filter { it.type == MCFPPBaseType.Float }.mapTo(hashSetOf()) { it.identifier }
                    if (fields.isNotEmpty()) parameters[id] = fields
                }
            }
            MirCopyPropagationFloat.forwardStaticFloatArguments(this, callbacks, parameters)
        }
        if (!config.enabled(PassIds.COMMANDS)) return
        if (config.enabled(PassIds.INLINE, 2) && config.enabled(PassIds.FRAMES) && config.enabled(PassIds.COPIES)) {
            val staticFrames = functions.mapNotNull { function ->
                function.optimizedStaticFrame?.let { function.namespaceID.toString() to it }
            }.toMap()
            MirStaticReturns.run(this, writable, staticFrames)
            if (config.enabled(PassIds.CONTROL)) MirStaticPredicates.run(this, writable, staticFrames)
        }
        MirFramePlanning.link(this, writable, functions, config, privateHelpers)
        val copies = config.enabled(PassIds.COPIES)
        if (copies && FloatProviders.enabled && config.enabled(PassIds.PROVIDERS))
            MirCopyPropagationStorage.forwardListScores(this, writable)
        val privateScores = if (copies) OptimizationPipeline.privateLocalScores(functions) else emptySet()
        if (copies) {
            MirScoreReadStores.combine(this, externalFunctions)
            val inlineHelpers = privateHelpers.takeIf { config.enabled(PassIds.INLINE, 2) }.orEmpty()
            for (id in writable) MirScoreReadStores.foldPresence(this, id, inlineHelpers)
            cleanScores(writable, privateScores)
            // Local copies can expose the second branch after removing a negated boolean transport.
            val usage = analysis.temporaryStorageUsage()
            for (id in writable)
                MirCopyPropagationScores.forwardLinkedConditions(this, id, privateScores, usage)
        }
        if (config.enabled(PassIds.FRAMES) && config.enabled(PassIds.INLINE, 2)) {
            if (config.enabled(PassIds.CONTEXTS)) {
                val regions = functions.mapNotNull { function ->
                    function.contextRegion?.let { function.namespaceID.toString() to it }
                }.filter { (id, region) -> id in writable && region.body in writable }.toMap()
                MirContextMacroDispatch.run(this, regions, writable)
            }
            MirReferenceCalls.simplifyGuardedCalls(this, writable, privateHelpers)
        }
        val framed = MirFramePlanning.runtimeFrameEntries(functions)
        if (copies && config.enabled(PassIds.FRAMES))
            MirFrameReturnCopies.run(this, writable, privateHelpers, framed)
        if (config.enabled(PassIds.CONTROL)) {
            val blocks = functions.asSequence().filterIsInstance<NoStackFunction>()
                .map { it.namespaceID.toString() }.filter { it in privateHelpers }.toSet()
            val changed = MirLoopReturns.coalesce(this, writable, blocks)
            if (copies && changed.isNotEmpty()) {
                MirFrameElision.collapseScoreTransports(this, changed)
                if (FloatProviders.enabled && config.enabled(PassIds.PROVIDERS))
                    MirCopyPropagationStorage.forwardListScores(this, changed)
                cleanScores(changed, privateScores)
            }
        }
        val privateWritable = writable.intersect(privateHelpers)
        if (copies && config.enabled(PassIds.CONTEXTS) && config.enabled(PassIds.INLINE, 2)) {
            pruneUnusedHelpers(privateWritable)
            MirContextMacroDispatch.forwardFrameCaptures(this, writable, privateWritable)
        }
        if (config.enabled(PassIds.CONTROL)) {
            val returns = MirUnusedReturns(this, writable - privateWritable)
            returns.strip(writable, preserveSuccess = writable - privateWritable)
            if (copies && FloatProviders.enabled && config.enabled(PassIds.PROVIDERS) && config.enabled(PassIds.FRAMES))
                MirVectorReturns.run(this, framed.intersect(privateWritable), privateWritable, returns)
            if (config.enabled(PassIds.INLINE, 2))
                MirReferenceCalls.inlineStraightLineCalls(this, writable - exportedEntrypoints, privateWritable, returns)
        }
        pruneUnusedHelpers(privateWritable)
        if (copies && FloatProviders.enabled && config.enabled(PassIds.PROVIDERS)) {
            val staticFrames = functions.mapNotNullTo(hashSetOf()) { it.optimizedStaticFrame }
            MirCopyPropagationStorage.forwardInlinedWrites(this, writable, staticFrames)
        }
        if (config.enabled(PassIds.FRAMES)) for (id in writable) {
            val body = bodies[id] ?: continue
            replace(id, MirFramePlanning.seedLiterals(body, seedStaticFrames =
                top.mcfpp.CompileSettings.foldIRConstants && config.enabled(PassIds.CONSTANTS)))
        }
        if (config.enabled(PassIds.FRAMES) && config.enabled(PassIds.DEAD))
            MirRecordFolding.removeUnusedIrSeeds(this, writable)
        if (copies) {
            val entityMethods = functions.filter { it.isEntityMember }.mapTo(hashSetOf()) { it.namespaceID.toString() }
            val changed = MirEntityFieldForwarding.run(this, writable, entityMethods)
            if (changed.isNotEmpty()) cleanScores(changed, privateScores)
        }
        if (copies) {
            if (TargetCapabilities.forVersion(top.mcfpp.Project.config.version)?.plainNbtText == true) {
                val displays = writable.filter { id -> bodies[id]?.any { it.op is MirInstruction.Tellraw } == true }
                for ((id, entry) in MirStorageFacts.forEntries(this, privateHelpers, framed, displays))
                    MirCopyPropagationScores.forwardIntDisplays(this, id, entry, privateScores)
            }
            if (FloatProviders.enabled && config.enabled(PassIds.PROVIDERS)) {
                for (id in writable)
                    MirCopyPropagationScores.forwardIntConditions(this, id, MirStorageFacts(bodies, id, id in framed), privateScores)
                MirStorageIntRmw.run(this, writable, framed)
            }
        }
    }

    private fun pruneUnusedHelpers(helpers: Set<String>) {
        val pending = ArrayDeque(helpers.intersect(ids))
        val analysis = analysis
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id in analysis.functionReferenceCounts || analysis.mayCallDynamically(id)) continue
            val effects = analysis.instructionEffects[id] ?: continue
            remove(id)
            effects.flatMap { it.calledTargets }.filterTo(pending) { it in helpers }
        }
    }

    private fun cleanScores(writable: Set<String>, privateScores: Set<MirLocation.Score>) {
        for (id in writable) {
            val body = bodies[id] ?: continue
            val forwarded = MirCopyPropagationScores.forwardScoreCopies(body, analysis, emptyMap(), privateScores)
            replace(id, forwarded)
            replace(id, MirDeadStoreAndLoad.compact(MirDeadStoreAndLoad.removeDeadLoads(forwarded, analysis)))
        }
    }

    companion object {

        fun functionPath(id: String) = "${id.substringBefore(':')}/function/${id.substringAfter(':')}.mcfunction"

        fun functionId(path: String): String? {
            val namespace = path.substringBefore('/')
            val relative = path.substringAfter('/', "").removeSuffix(".mcfunction")
            if (!path.endsWith(".mcfunction") || !relative.startsWith("function/")) return null
            return "$namespace:${relative.removePrefix("function/")}"
        }

        private fun resourceId(path: String): String? {
            val parts = path.split('/')
            if (parts.size < 3) return null
            val tag = parts[1] == "tags"
            val name = parts.drop(if (tag) 3 else 2).joinToString("/").substringBeforeLast('.')
            return (if (tag) "#" else "") + parts[0] + ":" + name
        }

        fun parseBody(text: String, tags: (String) -> Set<CommandTag> = { emptySet() }): Resource.FunctionBody {
            val newline = text.endsWith('\n') || text.endsWith('\r')
            val lines = if (text.isEmpty()) emptyList() else text.lines().let { if (newline) it.dropLast(1) else it }
            return Resource.FunctionBody(lines.map { MirCodec.parse(it, tags(it)) }, newline)
        }

        fun decode(path: String, bytes: ByteArray): Resource = when {
            path.endsWith(".mcfunction") -> parseBody(bytes.decodeToString()).let {
                Resource.FunctionBody(it.body, it.endsWithNewline, bytes)
            }
            path.endsWith(".json") -> Resource.Json(MirJsonInspectors.parse(bytes.decodeToString()), bytes)
            else -> Resource.Binary(bytes)
        }

        fun fromResources(resources: Map<String, Resource>) = LinkedMirProgram(resources)

        fun fromBytes(resources: Map<String, ByteArray>) = fromResources(resources.mapValues { (path, bytes) -> decode(path, bytes) })

        fun fromBodies(bodies: Map<String, List<MirStatement>>) =
            fromResources(bodies.mapKeys { functionPath(it.key) }.mapValues { Resource.FunctionBody(it.value, true) })

        fun merge(lower: Resource?, upper: Resource): Resource {
            val upperTag = (upper as? Resource.Json)?.value as? JSONObject ?: return upper
            val lowerTag = (lower as? Resource.Json)?.value as? JSONObject ?: return upper
            if (upperTag.getBooleanValue("replace")) return upper
            return combineTags(lowerTag, upperTag, inheritReplacement = true)
        }

        fun combineTags(lower: JSONObject, upper: JSONObject, inheritReplacement: Boolean): Resource.Json =
            Resource.Json(JSONObject(upper).apply {
                this["values"] = (lower.getJSONArray("values").orEmpty() + upper.getJSONArray("values").orEmpty())
                    .distinctBy { JSON.toJSONString(it) }
                if (inheritReplacement && lower.getBooleanValue("replace")) this["replace"] = true
            })

        private fun List<MirStatement>.sameStatements(other: List<MirStatement>) =
            size == other.size && indices.all { this[it] === other[it] }
    }
}

internal sealed interface FunctionReference {
    data class Named(val name: String) : FunctionReference
    data class Dynamic(val prefix: String, val suffix: String) : FunctionReference
}

private val resourceName = Regex("(?:#|(?<![a-z0-9_.-]))[a-z0-9_.-]+:[a-z0-9_./-]+")
private val dynamicFunction = Regex("\\bfunction\\s+([^\\s]*\\$\\([^\\s]*)")

private inline fun visitResourceNames(line: String, visit: (String) -> Unit) {
    if (':' in line) for (match in resourceName.findAll(line)) visit(match.value)
}

/** Cache the ordered references of an immutable function body across all linking phases. */
private fun functionReferences(body: List<MirStatement>): Set<FunctionReference> = buildSet {
    for (statement in body) {
        if (statement.op is MirInstruction.Comment) continue
        val catalog = (statement.op as? MirInstruction.Call)?.macroTargets
        if (catalog != null) {
            catalog.forEach { add(FunctionReference.Named(it)) }
            continue
        }
        visitFunctionTargets(statement.op) { target ->
            if (':' !in target && "$(" !in target) {
                val name = if (target.startsWith('#')) "#minecraft:${target.drop(1)}" else "minecraft:$target"
                add(FunctionReference.Named(name))
            }
        }
        val line = MirCodec.render(statement)
        visitResourceNames(line) { add(FunctionReference.Named(it)) }
        if ("$(" !in line) continue
        dynamicFunction.findAll(line).forEach { target ->
            val name = target.groupValues[1].removePrefix("#")
            val prefix = name.substringBefore("$(")
            val suffix = if (prefix.isEmpty()) name.substringAfterLast(')') else ""
            if (prefix.isNotEmpty() || suffix.isNotEmpty()) add(FunctionReference.Dynamic(prefix, suffix))
        }
    }
}

private fun visitFunctionTargets(op: MirInstruction, visit: (String) -> Unit) {
    when (op) {
        is MirInstruction.Call -> visit(op.target)
        is MirInstruction.Execute -> {
            for (clause in op.clauses) if (clause is ExecuteClause.OpaqueClause &&
                clause.tokens.firstOrNull() in setOf("if", "unless") && clause.tokens.getOrNull(1) == "function")
                clause.tokens.getOrNull(2)?.let(visit)
            visitFunctionTargets(op.body, visit)
        }
        is MirInstruction.ReturnRun -> visitFunctionTargets(op.body, visit)
        is MirInstruction.Opaque -> if (op.text.trimStart().startsWith("schedule ")) {
            val tokens = MirCodec.tokenize(op.text)
            if (tokens.getOrNull(1) in setOf("function", "clear")) tokens.getOrNull(2)?.let(visit)
        }
        else -> Unit
    }
}
