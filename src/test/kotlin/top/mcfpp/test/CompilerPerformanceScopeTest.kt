package top.mcfpp.test

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import top.mcfpp.Project
import top.mcfpp.analysis.Effect
import top.mcfpp.analysis.preparePrimitiveBodies
import top.mcfpp.antlr.mcfppLexer
import top.mcfpp.antlr.mcfppParser
import top.mcfpp.compiler.CompilationSession
import top.mcfpp.model.Namespace
import top.mcfpp.model.compound.DataTemplate
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.FileScope
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.model.scope.NamespaceScope
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.type.MCFPPBaseType
import kotlin.test.*
import kotlin.test.Test

class CompilerPerformanceScopeTest {
    @Test
    fun namespaceVisitsFileTemplatesWithoutNamespaceTemplates() = CompilationSession.runIsolated {
        val namespace = NamespaceScope("scope")
        val template = DataTemplate("File", namespace.identifier)
        namespace.journalFileFields.add(FileScope().apply { addTemplate(template.identifier, template) })

        val visited = mutableListOf<DataTemplate>()
        namespace.forEachTemplate(visited::add)

        assertEquals(listOf(template), visited)
    }

    @Test
    fun namespaceVisitsEachTemplateOnce() = CompilationSession.runIsolated {
        val namespace = NamespaceScope("scope")
        val first = DataTemplate("First", namespace.identifier)
        val second = DataTemplate("Second", namespace.identifier)
        val file = DataTemplate("File", namespace.identifier)
        namespace.addTemplate(first.identifier, first)
        namespace.addTemplate(second.identifier, second)
        namespace.journalFileFields.add(FileScope().apply { addTemplate(file.identifier, file) })

        val visited = mutableListOf<DataTemplate>()
        namespace.forEachTemplate(visited::add)

        assertEquals(mapOf(first to 1, second to 1, file to 1), visited.groupingBy { it }.eachCount())
    }

    @Test
    fun accessibleScopesTrackImportChangesAndSavepointRestore() = CompilationSession.runIsolated {
        val own = GlobalScope.getOrCreateNamespace("own").scope
        val file = FileScope().apply { namespaceField = own }
        own.journalFileFields.add(file)
        val selected = NamespaceScope("selected")
        val wildcard = NamespaceScope("wildcard")
        val original = Function("lookup", "selected", null)
        val imported = Function("lookup", "wildcard", null)
        selected.addFunction(original, false)
        wildcard.addFunction(imported, false)
        file.importField["selected"] = selected
        assertEquals(listOf(original), file.getAccessibleFunctionCandidates("lookup"))

        val checkpoint = CompilationSession.currentState.checkpoint()
        file.importField.values.remove(selected)
        file.importedNamespaceField["alias"] = wildcard
        assertEquals(listOf(imported), file.getAccessibleFunctionCandidates("lookup"))

        val shadow = Namespace("wildcard")
        val preferred = Function("lookup", "wildcard", null)
        shadow.scope.addFunction(preferred, false)
        GlobalScope.libNamespaces["wildcard"] = shadow
        assertEquals(listOf(preferred), file.getAccessibleFunctionCandidates("lookup"))
        file.namespaceField = NamespaceScope("temporary")
        val local = Function("lookup", "temporary", null)
        file.namespaceField.addFunction(local, false)
        assertEquals(listOf(local, preferred), file.getAccessibleFunctionCandidates("lookup"))

        checkpoint.restore()

        assertSame(own, file.namespaceField)
        assertEquals(listOf(original), file.getAccessibleFunctionCandidates("lookup"))
        assertNull(GlobalScope.libNamespaces["wildcard"])
    }

    @Test
    fun preparationIncludesTransitiveCompiledCalleesOnly() = CompilationSession.runIsolated {
        MCFPPStringTest.readFromString("""
            namespace perf.fixture
            func leaf(): int {
                /say leaf
                return 2
            }
            func middle(): int { return leaf(); }
            func unrelated(): int { return 3; }
        """.trimIndent())
        assertEquals(0, Project.errorCount)
        val namespace = GlobalScope.localNamespaces.getValue("perf.fixture").scope
        val middle = namespace.getFunctionCandidates("middle").single()
        val leaf = namespace.getFunctionCandidates("leaf").single()
        val unrelated = namespace.getFunctionCandidates("unrelated").single()
        assertNotNull(unrelated.typedIR)
        val syntax = mcfppParser(CommonTokenStream(mcfppLexer(CharStreams.fromString(
            "{ return perf.fixture:middle(); }"
        )))).curlBlock()
        val root = Function("root", namespace.identifier, syntax).apply { returnType = MCFPPBaseType.Int }

        val prepared = preparePrimitiveBodies(syntax, root)

        assertEquals(listOf(root), prepared.entries.map { it.function })
        assertEquals(setOf(root.declarationId, middle.declarationId, leaf.declarationId), prepared.graph.keys)
        assertEquals(Effect.ReadsRuntime, prepared.effects[root.declarationId])
        assertSame(prepared.graph, prepared.module.graph)
    }
}
