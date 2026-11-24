package top.mcfpp.mni.expand

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.mni.api.*
import top.mcfpp.type.MCFPPBaseType
import top.mcfpp.type.MCFPPPrivateType
import top.mcfpp.type.MCFPPType

/** Type-service overload selection reuses the source binder, including its default rules. */
internal class CompilerMacroTypes(private val binding: BindingEnvironment) : TypeService {
    @Suppress("UNCHECKED_CAST")
    private fun <T> ref(type: MCFPPType) = binding.types.ref(type) as TypeRef<T>
    override fun intType(): TypeRef<IntT> = ref(MCFPPBaseType.Int)
    override fun boolType(): TypeRef<BoolT> = ref(MCFPPBaseType.Bool)
    override fun floatType(): TypeRef<FloatT> = ref(MCFPPBaseType.Float)
    override fun stringType(): TypeRef<StringT> = ref(MCFPPBaseType.String)
    override fun voidType(): TypeRef<VoidT> = ref(MCFPPPrivateType.Void)
    override fun listType(element: TypeRef<*>): TypeRef<*> =
        binding.types.ref(top.mcfpp.type.MCFPPListType(binding.types.source(element)))

    override fun memberFunction(receiver: TypeRef<*>, name: String, argumentTypes: List<TypeRef<*>>): FunctionRef<*> {
        require(binding.types.owns(receiver) && argumentTypes.all(binding.types::owns))
        val candidates = binding.memberFunctions(receiver, name, SourceSpan.unknown().copy(file = binding.sourceFile))
        return candidates.map { it.function }.singleOrNull { candidate ->
            candidate.parameters().size == argumentTypes.size && candidate.parameters().zip(argumentTypes).all { (formal, actual) ->
                formal.type().sameType(actual)
            }
        } ?: error("No unique prepared member '${receiver.name()}.$name' for the given argument types")
    }
    override fun lookup(name: String): TypeRef<*> = binding.type(name) ?: error("Unknown or inaccessible source type '$name'")
    override fun function(name: String, argumentTypes: List<TypeRef<*>>): FunctionRef<*> {
        argumentTypes.forEach { require(binding.types.owns(it)) { "Argument type belongs to another source catalog" } }
        val candidates = binding.functions(name, SourceSpan.unknown().copy(file = binding.sourceFile))
        val arguments = argumentTypes.mapIndexed { index, type ->
            SourceSymbol("mniArgument$index", type, SymbolId(SessionId(0), -index.toLong() - 1))
        }
        val syntax = mcfppParser(
            CommonTokenStream(
                mcfppLexer(
                    CharStreams.fromString(
                        "$name(${arguments.joinToString(",") { it.name }})",
                        binding.sourceFile
                    )
                )
            )
        ).functionCall()
        val environment = BindingEnvironment(
            binding.types,
            arguments,
            candidates,
            binding.fields.values,
            sourceFile = binding.sourceFile,
            functionNames = mapOf(name to candidates),
            callCandidates = emptyMap()
        )
        return SnapshotSourceCodeBinder().call(syntax, environment).target.function
    }
}
