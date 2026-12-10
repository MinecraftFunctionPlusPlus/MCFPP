package top.mcfpp.core.lang.pool

import top.mcfpp.analysis.CompilerValue
import top.mcfpp.analysis.unwrapTyped
import top.mcfpp.analysis.ConstantBinding
import top.mcfpp.analysis.StorageAccess
import top.mcfpp.analysis.StorageReads
import top.mcfpp.core.lang.MCFPPTypeVar
import top.mcfpp.core.lang.Var
import top.mcfpp.core.lang.context.ContextAccessException
import top.mcfpp.model.compound.CompiledGenericDataTemplate
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPConcreteType
import top.mcfpp.type.MCFPPDataTemplateType
import top.mcfpp.type.MCFPPType
import top.mcfpp.type.MCFPPEntityRefType
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

internal object PoolTypes {
    const val namespace = "mcfpp.minecraft.entity"

    fun pool(type: MCFPPType) = specialization(type, "EntityPool")
    fun entry(type: MCFPPType) = specialization(type, "PoolEntry")

    private fun specialization(type: MCFPPType, name: String): List<MCFPPDataTemplateType>? {
        val template = (type as? MCFPPDataTemplateType)?.template as? CompiledGenericDataTemplate ?: return null
        if (template.originTemplate.namespace != namespace || template.originTemplate.identifier != name) return null
        return template.args.map { (it as? MCFPPTypeVar)?.value as? MCFPPDataTemplateType ?: return null }
    }

    fun generic(name: String, types: List<MCFPPType>): MCFPPDataTemplateType {
        val scope = GlobalScope.getUnsolvedImportNamespace(namespace)?.scope
        val template = GlobalScope.getTemplate(namespace, name) as? top.mcfpp.model.compound.GenericDataTemplate
            ?: scope?.getTemplate(name, List(types.size) { MCFPPConcreteType.Type })
        return template?.compile(types.map { MCFPPTypeVar(it) })?.getType()
            ?: throw ContextAccessException("EntityPool requires the bundled $name declaration")
    }

    fun handleType(): MCFPPDataTemplateType =
        GlobalScope.getUnsolvedImportNamespace(namespace)?.scope?.getTemplate("PoolHandle")?.getType()
            ?: throw ContextAccessException("EntityPool requires the bundled PoolHandle declaration")

    fun descriptor(value: Var<*>): PoolLayout {
        val types = pool(value.type) ?: throw ContextAccessException("Expected EntityPool<T, S>")
        val fields = payload(constant(value)) as? CompilerValue.Record
        val id = (payload(fields?.fields?.get("id")) as? CompilerValue.Text)?.value
            ?: throw ContextAccessException("EntityPool requires a known pool ID")
        return PoolLayout(id, types[0], types[1])
    }

    fun constant(value: Var<*>): CompilerValue? =
        StorageAccess.snapshot(value) ?: value.storageBinding?.let { binding ->
            val declaration = binding.data.declarations[binding.place] ?: return@let null
            if (!ConstantBinding.protected(declaration, binding.place, binding.data.facts)) return@let null
            StorageReads.constantFor(value.type, binding.copy(trustConstants = true), template = true)
        }

    fun payload(value: CompilerValue?): CompilerValue? = value?.unwrapTyped()
}

internal class PoolLayout(val id: String, val target: MCFPPDataTemplateType, val state: MCFPPDataTemplateType) {
    val targetRef = MCFPPEntityRefType(target)
    val ownerTag = "mcfpp.ep.${hash(id).take(24)}"
    val active = carrier("active")
    val free = carrier("free")
    val staged = carrier("staged")
    val fields: List<PoolField>
    val fingerprint: String

    init {
        if (!target.template.isEntityTemplate || state.template.isEntityTemplate || !state.hasRuntimeRepresentation)
            throw ContextAccessException("EntityPool expects an entity template and a storable data template")
        fields = layout(state, emptyList(), emptySet())
        val scores = fields.flatMap { it.leaves() }.mapNotNull { it.objective }
        if (scores.toSet().size != scores.size) throw ContextAccessException("EntityPool score field names collide")
        val shape = fields.flatMap { it.nodes() }.joinToString("\n") {
            "${it.nbtPath}:${it.type.typeId}:${it.objective}:${it.optional}:${it.presencePaths}"
        }
        fingerprint = hash("1:${target.typeId}:${state.typeId}\n$shape")
        val prior = top.mcfpp.compiler.CompilationSession.currentState.entityPoolLayouts.putIfAbsent(id, fingerprint)
        if (prior != null && prior != fingerprint)
            throw ContextAccessException("EntityPool ID '$id' has conflicting entity or state types")
    }

    private fun carrier(role: String): UUID =
        UUID.nameUUIDFromBytes("mcfpp:entity_pool:$id:$role".toByteArray(StandardCharsets.UTF_8))

    private fun layout(type: MCFPPDataTemplateType, prefix: List<String>, ancestors: Set<MCFPPType>,
                       presencePaths: List<String> = emptyList()): List<PoolField> {
        if (type in ancestors) throw ContextAccessException("Recursive EntityPool state field '${prefix.joinToString(".")}'")
        return type.instanceFields.sortedBy { it.identifier }.map { declaration ->
            val path = prefix + declaration.identifier
            val nbtPath = path.joinToString(".", transform = StorageAccess::quotedKey)
            val optional = declaration.nullable
            val base = declaration.type
            val children = (base as? MCFPPDataTemplateType)?.takeUnless { it.template.isEntityTemplate }?.let {
                layout(it, path, ancestors + type, if (optional) presencePaths + nbtPath else presencePaths)
            }
            val objective = if (base == MCFPPBaseType.Int) "ep" + hash("$id/$nbtPath").take(14) else null
            PoolField(declaration, nbtPath, objective, optional, children, presencePaths)
        }
    }

    companion object {
        fun hash(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

internal data class PoolField(
    val declaration: Var<*>,
    val nbtPath: String,
    val objective: String?,
    val optional: Boolean,
    val children: List<PoolField>?,
    val presencePaths: List<String>,
) {
    val name get() = declaration.identifier
    val type get() = declaration.type

    fun leaves(): List<PoolField> = children?.flatMap { it.leaves() } ?: listOf(this)
    fun nodes(): List<PoolField> = listOf(this) + children.orEmpty().flatMap { it.nodes() }
}

/** Project contracts without changing the physical state layout. */
internal fun projectPoolFields(fields: List<PoolField>, target: MCFPPDataTemplateType): List<PoolField> {
    val locations = fields.associateBy(PoolField::name)
    return target.instanceFields.map { declaration ->
        val field = locations[declaration.identifier]
            ?: throw ContextAccessException("State view '$target' has no pool field '${declaration.identifier}'")
        if (field.type != MCFPPBaseType.Any && !declaration.type.isSubOf(field.type) ||
            field.objective != null && declaration.type != field.type ||
            field.declaration.isConst && !declaration.isConst)
            throw ContextAccessException("State view '$target' changes the layout or contract of '${field.name}'")
        val nested = declaration.type as? MCFPPDataTemplateType
        val children = field.children?.let { if (nested == null) it else projectPoolFields(it, nested) }
        field.copy(declaration = declaration, optional = field.optional && declaration.nullable, children = children)
    }
}
