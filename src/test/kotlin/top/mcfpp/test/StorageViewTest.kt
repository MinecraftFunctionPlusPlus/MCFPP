package top.mcfpp.test

import top.mcfpp.CompileSettings
import top.mcfpp.Project
import top.mcfpp.analysis.*
import top.mcfpp.core.lang.*
import top.mcfpp.model.function.Function
import top.mcfpp.model.scope.GlobalScope
import top.mcfpp.nbt.tags.primitive.ByteTag
import top.mcfpp.nbt.tags.primitive.IntTag
import top.mcfpp.test.util.MCFPPStringTest
import top.mcfpp.test.util.ScoreCommandExecutor
import top.mcfpp.type.*
import kotlin.test.*
import kotlin.test.Test

class StorageViewTest {
    @Test fun coordinateViewInitializersAndOrdinaryCopiesAreIndependent() {
        val main = compile("""
            func main(){
                var position=1 2 3
                var alias=position as pos3
                var copy=position
                var replacement=9 8 7
                alias.x=replacement.x
                var pair=4 5
                var pairAlias=pair as pos2
                pairAlias.z=replacement.y
                var unset: pos3
            }
        """)
        val position = assertIs<Pos3Var>(main.scope.getVar("position"))
        val alias = assertIs<Pos3Var>(main.scope.getVar("alias"))
        val copy = assertIs<Pos3Var>(main.scope.getVar("copy"))
        val replacement = assertIs<Pos3Var>(main.scope.getVar("replacement"))
        val originalBinding = assertNotNull(position.storageBinding)
        val aliasBinding = assertNotNull(alias.storageBinding)
        assertNotSame(originalBinding.data, aliasBinding.data)
        assertNotEquals(originalBinding.place, aliasBinding.place)
        assertNotEquals(originalBinding.place, StorageAccess.ensure(copy).place)
        assertNotEquals(originalBinding.place, assertNotNull(replacement.storageBinding).place)
        val member = assertIs<PosDimension>(alias.getMemberVar("x", top.mcfpp.model.Member.AccessModifier.PUBLIC).candidate)
        assertSame(alias, member.parent)
        assertEquals("x", member.identifier)
        assertSame(aliasBinding.data, assertNotNull(member.storageBinding).data)
        assertEquals(aliasBinding.place.index(0), assertNotNull(member.storageBinding).place)
        assertEquals(originalBinding.place.index(0), assertNotNull(position.getMemberVar("x", top.mcfpp.model.Member.AccessModifier.PUBLIC).candidate?.storageBinding).place)
        assertEquals("1 2 3", assertIs<Pos3Var>(StorageAccess.read(position)).toCommandPart().toString())
        assertEquals("9 2 3", assertIs<Pos3Var>(StorageAccess.read(alias)).toCommandPart().toString())
        assertEquals("1 2 3", assertIs<Pos3Var>(StorageAccess.read(copy)).toCommandPart().toString())
        assertEquals("9 8 7", assertIs<Pos3Var>(StorageAccess.read(replacement)).toCommandPart().toString())
        val pair = assertIs<Pos2Var>(main.scope.getVar("pair"))
        val pairAlias = assertIs<Pos2Var>(main.scope.getVar("pairAlias"))
        val pairBinding = assertNotNull(pair.storageBinding)
        val pairAliasBinding = assertNotNull(pairAlias.storageBinding)
        assertNotSame(pairBinding.data, pairAliasBinding.data)
        assertNotEquals(pairBinding.place, pairAliasBinding.place)
        val z = assertIs<PosDimension>(pairAlias.getMemberVar("z", top.mcfpp.model.Member.AccessModifier.PUBLIC).candidate)
        assertSame(pairAlias, z.parent)
        assertEquals("z", z.identifier)
        assertEquals(pairAliasBinding.place.index(1), assertNotNull(z.storageBinding).place)
        assertEquals("4 5", assertIs<Pos2Var>(StorageAccess.read(pair)).toCommandPart().toString())
        assertEquals("4 8", assertIs<Pos2Var>(StorageAccess.read(pairAlias)).toCommandPart().toString())
        val unset = assertIs<Pos3Var>(main.scope.getVar("unset"))
        assertEquals(ValueState.UNINITIALIZED, StorageAccess.ensure(unset).data.facts.read(StorageAccess.ensure(unset).place)!!.state)
        assertNull(StorageAccess.snapshot(unset))
        val unknown = assertNotNull(unset.getMemberVar("x", top.mcfpp.model.Member.AccessModifier.PUBLIC).candidate)
        assertNull(StorageAccess.snapshot(unknown))
        assertEquals(StorageLayout.CompilerOnly, assertNotNull(unknown.storageBinding).data.layout)
        assertEquals(assertNotNull(unset.storageBinding).place.index(0), assertNotNull(unknown.storageBinding).place)
        assertFalse(main.commands.any { it.toString().startsWith("data modify ") && (" set value " in it.toString() || " set from " in it.toString()) })
        assertEquals(0, Project.errorCount)
    }

    @Test fun coordinateSnapshotsRestoreCompilerOnlyValuesAndMemberDimensions() {
        val main = compile("func main(){ var unset: pos3; }")
        val unset = assertNotNull(main.scope.getVar("unset"))
        assertEquals(ValueState.UNINITIALIZED, StorageAccess.ensure(unset).data.facts.read(StorageAccess.ensure(unset).place)!!.state)
        assertNull(StorageAccess.snapshot(unset))
        assertEquals(StorageLayout.CompilerOnly, StorageAccess.ensure(unset).data.layout)
        assertNull(StorageAccess.snapshot(unset))
        Function.currFunction = main
        val before = main.commands.size
        fun dimension(prefix: String, number: CompilerValue) = CompilerValue.Typed(
            MCFPPPrivateType.MCFPPCoordinateDimension.typeId,
            CompilerValue.Sequence(listOf(CompilerValue.Text(prefix), number)))
        val two = assertIs<Pos2Var>(StorageAccess.literal(MCFPPBaseType.Pos2, CompilerValue.Sequence(listOf(
            dimension("", CompilerValue.DoubleBits(0.0.toRawBits())),
            dimension("~", CompilerValue.Integral(Long.MAX_VALUE)))), "two"))
        val three = assertIs<Pos3Var>(StorageAccess.literal(MCFPPBaseType.Pos3, CompilerValue.Sequence(listOf(
            dimension("^", CompilerValue.FloatBits((-0.0f).toRawBits())),
            dimension("", CompilerValue.DoubleBits(1.234567890123.toRawBits())),
            dimension("~", CompilerValue.Integral(9007199254740993L)))), "three"))
        val originalSnapshots = listOf(two, three).associate { it.type.typeId to assertNotNull(StorageAccess.snapshot(it)) }
        two.bindDeclaration()
        three.bindDeclaration()
        for (original in listOf(two, three)) {
            val snapshot = assertIs<CompilerValue.Typed>(StorageAccess.snapshot(original))
            assertEquals(StorageLayout.CompilerOnly, StorageAccess.ensure(original).data.layout)
            val restored = assertNotNull(StorageAccess.read(original))
            assertEquals(snapshot, StorageAccess.snapshot(restored))
            assertEquals(original.toCommandPart().toString(), restored.toCommandPart().toString())
            val dimensions = if (restored is Pos2Var) {
                listOf("x", "z")
            } else {
                assertIs<Pos3Var>(restored)
                listOf("x", "y", "z")
            }
            for ((index, name) in dimensions.withIndex()) {
                val member = assertIs<PosDimension>(restored.getMemberVar(name, top.mcfpp.model.Member.AccessModifier.PUBLIC).candidate)
                assertSame(StorageAccess.ensure(restored).data, StorageAccess.ensure(member).data)
                assertEquals(StorageAccess.ensure(restored).place.index(index), StorageAccess.ensure(member).place)
                val frozen = assertIs<CompilerValue.Typed>(StorageAccess.snapshot(member))
                assertEquals(StorageLayout.CompilerOnly, StorageAccess.ensure(member).data.layout)
                val read = assertIs<PosDimension>(StorageAccess.read(member))
                assertEquals(frozen, StorageAccess.snapshot(read))
                StorageAccess.write(member, PosDimension("~", 99L))
                val independent = assertIs<PosDimension>(StorageAccess.restore(member.type, frozen, "independent"))
                assertEquals(frozen, StorageAccess.snapshot(independent))
            }
            val sequence = assertIs<CompilerValue.Sequence>(snapshot.payload)
            assertNull(StorageAccess.restore(original.type, CompilerValue.Typed(original.type.typeId, CompilerValue.Sequence(sequence.elements.dropLast(1))), "short"))
            assertNull(StorageAccess.restore(original.type, CompilerValue.Typed(MCFPPBaseType.Int.typeId, sequence), "foreign"))
            val wrongMember = CompilerValue.Typed(MCFPPBaseType.Int.typeId, assertIs<CompilerValue.Typed>(sequence.elements[0]).payload)
            assertNull(StorageAccess.restore(original.type, CompilerValue.Typed(original.type.typeId, CompilerValue.Sequence(listOf(wrongMember) + sequence.elements.drop(1))), "wrongMember"))
            assertNull(StorageAccess.restore(original.type, CompilerValue.NullValue, "unknown"))
        }
        val restoredTwo = assertIs<Pos2Var>(StorageAccess.restore(two.type, originalSnapshots.getValue(two.type.typeId), "twoCopy"))
        assertEquals(0.0.toRawBits(), (restoredTwo.x.number as Double).toRawBits())
        assertEquals(Long.MAX_VALUE, restoredTwo.z.number)
        assertEquals("0.0", restoredTwo.x.toCommandPart().toString())
        val restoredThree = assertIs<Pos3Var>(StorageAccess.restore(three.type, originalSnapshots.getValue(three.type.typeId), "threeCopy"))
        assertEquals((-0.0f).toRawBits(), (restoredThree.x.number as Float).toRawBits())
        assertEquals(1.234567890123.toRawBits(), (restoredThree.y.number as Double).toRawBits())
        assertEquals(9007199254740993L, restoredThree.z.number)
        assertEquals("^", restoredThree.x.toCommandPart().toString())
        assertEquals("~", PosDimension("~", 0.0).toCommandPart().toString())
        val dimension = MCFPPPrivateType.MCFPPCoordinateDimension
        assertNull(StorageAccess.restore(dimension, CompilerValue.Typed(dimension.typeId, CompilerValue.Sequence(listOf(CompilerValue.Text("?"), CompilerValue.Integral(1)))), "invalidPrefix"))
        assertNull(StorageAccess.restore(dimension, CompilerValue.Typed(dimension.typeId, CompilerValue.Sequence(listOf(CompilerValue.Text(""), CompilerValue.Bool(true)))), "invalidNumber"))
        assertEquals(before, main.commands.size, "Compiler-only coordinates must not emit runtime storage")
        assertEquals(0, Project.errorCount)
    }

    @Test fun enumSnapshotsKeepNominalIdentityAndEncodeMemberPayloads() {
        val main = compile("""
            enum Choice { One="fixture:payload", Two={label:"x"} }
            func main(){}
        """)
        val enum = assertNotNull(GlobalScope.localNamespaces.getValue("default.test").scope.getEnum("Choice"))
        val type = enum.getType()
        Function.currFunction = main
        val snapshots = mutableListOf<CompilerValue>()
        for ((ordinal, expected) in listOf("\"fixture:payload\"", "{\"label\":\"x\"}").withIndex()) {
            val member = assertNotNull(enum.getMember(ordinal))
            val value = top.mcfpp.core.lang.obj.EnumVar(enum, member, "enum_$ordinal")
            val snapshot = assertIs<CompilerValue.Typed>(StorageAccess.snapshot(value))
            assertEquals(type.typeId, snapshot.type)
            snapshots.add(snapshot)
            val restored = assertIs<top.mcfpp.core.lang.obj.EnumVar>(StorageAccess.restore(type, snapshot, "restored"))
            assertSame(member, restored.value)
            assertEquals(type.typeId, restored.type.typeId)
            val encoded = member.data
            assertEquals(encoded, StorageAccess.constantEncoding(value))
            val destination = top.mcfpp.lib.NBTPath.temp.memberIndex("encoded_$ordinal")
            StorageAccess.encodeTo(destination, value)
            val machine = execute(main)
            assertEquals(encoded, machine.readNbt("mcfpp:system", "temp.encoded_$ordinal"))
            val fields = assertIs<CompilerValue.Record>(snapshot.payload).fields
            assertNull(StorageAccess.restore(type, CompilerValue.Typed(type.typeId, CompilerValue.Record(fields + ("ordinal" to CompilerValue.Integral(Long.MAX_VALUE)))), "invalid"))
            assertNull(StorageAccess.restore(type, CompilerValue.Typed(type.typeId, CompilerValue.Record(fields + ("data" to CompilerValue.Nbt("0")))), "invalid"))
            assertNull(StorageAccess.restore(type, CompilerValue.Typed(TypeId.Declaration("enum", "other", "Choice"), snapshot.payload), "foreign"))
            member.data = IntTag(99)
            assertEquals(snapshot, StorageAccess.snapshot(value))
            assertEquals(encoded, StorageAccess.constantEncoding(value))
            assertEquals(expected, top.mcfpp.backend.NbtEncoding.snbt(assertNotNull(StorageAccess.constantEncoding(value.asNBTVar()))))
        }
        val nested = CompilerValue.Record(mapOf("string" to snapshots[0], "compound" to CompilerValue.Sequence(listOf(snapshots[1]))))
        val projected = assertIs<top.mcfpp.nbt.tags.CompoundTag>(StorageAccess.snapshotTag(nested))
        assertEquals("fixture:payload", assertIs<top.mcfpp.nbt.tags.primitive.StringTag>(projected["string"]).value)
        val list = assertIs<top.mcfpp.nbt.tags.collection.ListTag>(projected["compound"])
        val second = assertIs<top.mcfpp.nbt.tags.CompoundTag>(list[0])
        assertEquals("x", assertIs<top.mcfpp.nbt.tags.primitive.StringTag>(second["label"]).value)
        assertNull(StorageAccess.snapshot(top.mcfpp.core.lang.obj.EnumVar(enum, "unknown")))
    }

    private fun compile(source: String, version: String = "26.3", inspectStorage: Boolean = false): Function {
        val optimization = Project.config.optimization
        try {
            // The storage encoding assertions inspect the actual initialization, including
            // locals whose lifetime is otherwise eliminated by command cleanup.
            if (inspectStorage) Project.config.optimization = optimization.copy(level = 0)
            MCFPPStringTest.readFromString(source.trimIndent(), version = version)
            assertEquals(0, Project.errorCount)
            return GlobalScope.localNamespaces.getValue("default.test").scope.functions.getValue("main").single()
        } finally {
            Project.config.optimization = optimization
        }
    }

    private fun execute(function: Function, prefix: List<String> = emptyList()): ScoreCommandExecutor =
        ScoreCommandExecutor(prefix + function.commands.analyzeAll(), GlobalScope.localNamespaces.values
            .flatMap { it.scope.functions.values.flatten() }.associate { it.namespaceID.toString() to it.commands.analyzeAll() })
            .also { assertEquals(0, it.stackDepth) }

    private fun reset(version: String = "26.3") {
        val function = compile("func main() {}", version)
        Function.currFunction = function
        function.commands.clear()
    }

    @Test fun aNumericViewInitializerCopiesWithoutNumericConversion() {
        val function = compile("func main(){ var value = 7; var view = value as float; }", inspectStorage = true)
        val view = function.scope.getVar("view")!!
        val original = function.scope.getVar("value")!!.storageBinding!!
        val copied = view.storageBinding!!
        assertNotSame(original.data, copied.data)
        assertNotEquals(original.place, copied.place)
        val access = assertIs<ValueRef.TypedView>(copied.view)
        assertEquals(copied.place, access.place)
        val read = assertIs<ValueRef.Read>(access.source)
        assertEquals(copied.place, read.place)
        assertEquals(MCFPPBaseType.Int.typeId, read.type)
        assertEquals(MCFPPBaseType.Int, StorageAccess.actualType(view))
        assertEquals(MCFPPBaseType.Float, view.type)
        assertFalse(copied.trustConstants)
        val commands = function.commands.analyzeAll().filterNot { it.startsWith("#") }
        assertEquals(1, commands.count { it.endsWith(".value set value 7") || it.endsWith("stack_frame prepend value {value:7}") },
            commands.toString())
        assertFalse(commands.any { it.contains("from_int") || it.contains("_scoreto") }, commands.toString())
        assertTrue(commands.any { it.contains("stack_frame[0].view") && it.contains("set from") }, commands.toString())
        assertEquals(1, Project.warningCount)
    }

    @Test fun templateViewInitializersCopyWritesAndPreserveSiblingFacts() {
        val main = compile("""
            data Source { var value: int; var sibling: int; }
            data Target { var value: int; var sibling: int; }
            func main(){
                var source = {value:2, sibling:9} as Source
                source.sibling = 9
                var first = source as Target
                var second = source as Target
                external before = second.value
                first.value = 7
                external result = source.value + second.value
                external preserved = second.sibling
            }
        """)
        val source = main.scope.getVar("source")!!
        assertNotEquals(source.storageBinding!!.place, main.scope.getVar("first")!!.storageBinding!!.place)
        assertNotEquals(source.storageBinding!!.place, main.scope.getVar("second")!!.storageBinding!!.place)
        val machine = execute(main)
        assertEquals(2, machine.read(main.scope.getVar("before") as MCInt))
        assertEquals(4, machine.read(main.scope.getVar("result") as MCInt))
        assertEquals(9, machine.read(main.scope.getVar("preserved") as MCInt))
        assertIs<ValueKnowledge.Constant>(source.storageBinding!!.data.facts.read(source.storageBinding!!.place.field("sibling"))!!.value)
    }

    @Test fun aViewNeverAddsMissingFieldsOrCallsATemplateConstructor() {
        val main = compile("""
            data Target {
                var present: int
                var missing: int
                new(){
                    /say constructor
                    return {present: 0, missing: 0}
                }
            }
            func main(){ var source = {present:4}; var view = source as Target; }
        """, inspectStorage = true)
        val commands = main.commands.analyzeAll().joinToString("\n")
        assertFalse(commands.contains("constructor"), commands)
        assertFalse(commands.contains("missing set"), commands)
        assertTrue(commands.contains("set from"), commands)
        assertEquals(1, Project.warningCount)
    }

    @Test fun ordinaryTemplateAssignmentCopiesThePayloadIntoAnIndependentPlace() {
        val main = compile("""
            data Source { var value: int; var sibling: int; }
            func main(){
                var source = {value:2, sibling:9} as Source
                var copied = source
                copied.value = 10
                external result = source.value + copied.value
                source.sibling = 4
                external preserved = copied.sibling
            }
        """)
        assertNotEquals(main.scope.getVar("source")!!.storageBinding!!.place,
            main.scope.getVar("copied")!!.storageBinding!!.place)
        val machine = execute(main)
        assertEquals(12, machine.read(main.scope.getVar("result") as MCInt))
        assertEquals(9, machine.read(main.scope.getVar("preserved") as MCInt))
    }

    @Test fun unprovenButAccessibleReinterpretationWarnsAndUsesSourceEncoding() {
        val main = compile("func main(){ var value = 7; external view = value as bool; external result = view == true; }", inspectStorage = true)
        assertEquals(1, Project.warningCount)
        val commands = main.commands.analyzeAll().joinToString("\n")
        assertFalse(commands.contains("from_float") || commands.contains("from_int"), commands)
        val value = main.scope.getVar("value")!!
        assertEquals(TypeKnowledge.Exact(MCFPPBaseType.Int.typeId), value.storageBinding!!.data.facts.read(value.storageBinding!!.place)!!.type)
        val emitted = main.commands.analyzeAll()
        val viewPath = StorageAccess.ensure(main.scope.getVar("view")!!).path.toCommandPart()
        val machine = ScoreCommandExecutor(emitted.dropLast(1) +
            "data modify storage mcfpp:system temp.copied set from $viewPath" + emitted.last())
        assertEquals(IntTag(7), machine.readNbt("mcfpp:system", "temp.copied"))
    }

    @Test fun legacyFloatRejectsScalarLayoutAccessWithoutUsingNumericConversion() {
        reset("1.20.2")
        val view = StorageAccess.view(MCInt(7), MCFPPBaseType.Float)
        assertTrue(Function.currFunction.commands.isEmpty())
        assertTrue(StorageAccess.read(view).isError)
        assertEquals(1, Project.errorCount)
        assertFalse(Function.currFunction.commands.analyzeAll().any { it.contains("_scoreto") })
    }

    @Test fun unknownAnyCanBeCopiedAndReinterpretedWithoutATagOrCheck() {
        reset()
        val source = MCAny("source").apply { nbtPath = top.mcfpp.lib.NBTPath.temp.memberIndex(identifier) }
        StorageAccess.bindIncomingParameter(source)
        val copied = MCAny("copied").apply { nbtPath = top.mcfpp.lib.NBTPath.temp.memberIndex(identifier) }.assignedBy(source)
        assertNotEquals(StorageAccess.ensure(source).place, StorageAccess.ensure(copied).place)
        assertEquals(ValueState.INITIALIZED, StorageAccess.ensure(copied).data.facts.read(StorageAccess.ensure(copied).place)!!.state)
        assertNull(StorageAccess.snapshot(copied))
        assertNull(copied.inferredType)
        val view = StorageAccess.view(copied, MCFPPBaseType.Int)
        assertEquals(copied.storageBinding!!.place, view.storageBinding!!.place)
        StorageAccess.read(view)
        assertEquals(0, Project.warningCount)
        val commands = Function.currFunction.commands.analyzeAll().joinToString("\n")
        assertTrue(commands.contains("set from"), commands)
        assertFalse(commands.contains("type:") || commands.contains("if data"), commands)
    }

    @Test fun materializationKeepsConstantsAndRepeatedReadsReuseTheirVersion() {
        reset()
        val source = MCInt(4).apply { bindDeclaration() }
        val view = StorageAccess.view(source, MCFPPBaseType.Int)
        val before = StorageAccess.snapshot(source)
        StorageAccess.materialize(view)
        StorageAccess.read(view)
        val size = Function.currFunction.commands.size
        StorageAccess.read(view)
        assertEquals(size, Function.currFunction.commands.size)
        assertEquals(before, StorageAccess.snapshot(source))
        view.assignedBy(MCInt(8))
        val read = StorageAccess.read(source)
        assertEquals(8, (StorageAccess.snapshot(source) as CompilerValue.Typed).payload.let { (it as CompilerValue.Integral).value.toInt() })
        assertEquals(source.storageBinding!!.place, read.storageBinding!!.place)
    }

    @Test fun erasedBranchKnowledgeIsIndependentOfConstantFolding() {
        val old = CompileSettings.foldIRConstants
        try {
            for (enabled in listOf(true, false)) for (sameType in listOf(true, false)) {
                CompileSettings.foldIRConstants = enabled
                val main = compile("""
                    func main(){
                        external flag = true
                        var value: any = 1
                        if(flag){ value = 2; } else { value = ${if (sameType) "3" else "false"}; }
                        external result = (value as int) + 5
                    }
                """)
                assertNotNull(main.typedIR)
                val value = main.scope.getVar("value") as MCAny
                if (sameType) assertEquals(TypeKnowledge.Exact(MCFPPBaseType.Int.typeId), value.typeKnowledge)
                else assertEquals(setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId), (value.typeKnowledge as TypeKnowledge.Candidates).types)
                assertEquals(7, execute(main).read(main.scope.getVar("result") as MCInt))
            }
        } finally { CompileSettings.foldIRConstants = old }
    }

    @Test fun erasedParametersReturnsAndSequentialCallsKeepSeparatePayloads() {
        val main = compile("""
            func identity(value: any): any { return value; }
            func main(){
                var first = identity(4)
                var second = identity(9)
                external result = first + second
            }
        """)
        assertEquals(13, execute(main).read(main.scope.getVar("result") as MCInt))
        assertEquals(MCFPPBaseType.Int, (main.scope.getVar("first") as MCAny).inferredType)
        assertNull(StorageAccess.snapshot(assertNotNull(main.scope.getVar("first"))))
        assertNotEquals((main.scope.getVar("first") as MCAny).nbtPath.toCommandPart().toString(),
            (main.scope.getVar("second") as MCAny).nbtPath.toCommandPart().toString())
    }

    @Test fun erasedEncodingRetainsBooleanByteAndIntegerTagIdentity() {
        reset()
        val integer = MCAny("integer").assignedBy(MCInt(4))
        val boolean = MCAny("boolean").assignedBy(top.mcfpp.core.lang.bool.ScoreBool(true))
        assertIs<IntTag>(StorageAccess.constantEncoding(integer))
        assertIs<ByteTag>(StorageAccess.constantEncoding(boolean))
        assertEquals(MCFPPBaseType.Int, integer.inferredType)
        assertEquals(MCFPPBaseType.Bool, boolean.inferredType)
    }

    @Test fun returnedTypeKnowledgeDoesNotEvaluateAnOrdinaryFunctionForConstantArguments() {
        val main = compile("""
            func choose(flag: bool): any {
                if(flag){ return 2; } else { return false; }
            }
            func main(){ var value = choose(true); external result = (value as int) + 4; }
        """)
        val value = main.scope.getVar("value") as MCAny
        assertEquals(setOf(MCFPPBaseType.Int.typeId, MCFPPBaseType.Bool.typeId),
            (value.typeKnowledge as TypeKnowledge.Candidates).types)
        assertNull(StorageAccess.snapshot(value))
        assertEquals(6, execute(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun anOpaqueUserCallInvalidatesAViewAndAProvenPureCallKeepsItsFacts() {
        val main = compile("""
            func pure() {}
            func change(){
                /data modify storage mcfpp:system stack_frame[1].value set value 8
            }
            func main(){
                var value = 4
                var view = value as int
                pure()
                external before = view
                change()
                external result = value + 1
            }
        """)
        val functions = GlobalScope.localNamespaces.getValue("default.test").scope.functions
        assertEquals(Effect.Pure, functions.getValue("pure").single().runtimeEffect)
        assertEquals(Effect.Unknown, functions.getValue("change").single().runtimeEffect)
        assertNull(StorageAccess.snapshot(assertNotNull(main.scope.getVar("value"))))
        val machine = execute(main)
        assertEquals(4, machine.read(main.scope.getVar("before") as MCInt))
        assertEquals(9, machine.read(main.scope.getVar("result") as MCInt))
    }

    @Test fun anUnannotatedNativeCallFlushesAndInvalidatesObservedData() {
        reset()
        val source = MCInt(4, "value").apply { bindDeclaration() }
        Function.currFunction.scope.putVar("value", source)
        val view = StorageAccess.view(source, MCFPPBaseType.Int)
        top.mcfpp.model.function.NativeFunction("opaque", javaMethod = StorageViewTest::class.java.getMethod("opaqueWrite", top.mcfpp.mni.NativeCallContext::class.java))
            .invoke(emptyList(), null)
        assertNull(StorageAccess.snapshot(source))
        val read = StorageAccess.read(view) as MCInt
        val commands = listOf("data modify storage mcfpp:system stack_frame prepend value {}") +
            Function.currFunction.commands.analyzeAll() + "data remove storage mcfpp:system stack_frame[0]"
        val machine = ScoreCommandExecutor(commands)
        assertEquals(8, machine.read(read))
        assertEquals(0, machine.stackDepth)
    }

    companion object {
        @JvmStatic fun opaqueWrite(@Suppress("UNUSED_PARAMETER") context: top.mcfpp.mni.NativeCallContext) {
            Function.addCommand("data modify storage mcfpp:system stack_frame[0].value set value 8")
        }
    }

    @Test fun templateParametersAndReturnsCopyThePayloadAcrossFrames() {
        val main = compile("""
            data Payload { var value: int; }
            func adjust(value: Payload): Payload { value.value += 3; return value; }
            func main(){
                var source = {value:2} as Payload
                var first = adjust(source)
                var second = adjust(source)
                external result = first.value + second.value
                external preserved = source.value
            }
        """)
        val machine = execute(main)
        assertEquals(10, machine.read(main.scope.getVar("result") as MCInt))
        assertEquals(2, machine.read(main.scope.getVar("preserved") as MCInt))
        assertNotEquals(main.scope.getVar("first")!!.storageBinding!!.place, main.scope.getVar("second")!!.storageBinding!!.place)
    }

    @Test fun recursiveCallsPreserveAnUnconsumedErasedReturn() {
        val main = compile("""
            func identity(value: int): any { return value; }
            func sum(value: int): int {
                if(value <= 0){ return 0; }
                return (identity(value) as int) + sum(value - 1)
            }
            func main(){ external result = sum(4); }
        """)
        assertEquals(10, execute(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun anEarlierArgumentSurvivesARecursiveCallInALaterArgument() {
        val main = compile("""
            func identity(value: int): any { return value; }
            func add(left: int, right: int): int { return left + right; }
            func sum(value: int): int {
                if(value <= 0){ return 0; }
                return add(identity(value) as int, sum(value - 1))
            }
            func main(){ external result = sum(4); }
        """)
        assertEquals(10, execute(main).read(main.scope.getVar("result") as MCInt))
    }

    @Test fun aNativeConcreteContainerMutationCommitsBeforeItsFactsAreInvalidated() {
        val main = compile("""
            func main(){
                var values: list<int> = [1,2]
                values.add(3)
                /data modify storage mcfpp:system temp.observed set from storage mcfpp:system stack_frame[0].values
            }
        """)
        assertNull(StorageAccess.snapshot(assertNotNull(main.scope.getVar("values"))))
        val payload = execute(main).readNbt("mcfpp:system", "temp.observed") as top.mcfpp.nbt.tags.collection.ListTag
        assertEquals(listOf(1, 2, 3), payload.map { (it as IntTag).value })
    }
}
