package top.mcfpp.model.function

import top.mcfpp.Project
import top.mcfpp.annotations.InsertCommand
import top.mcfpp.command.Command
import top.mcfpp.command.Comment
import top.mcfpp.command.CommentLevel
import top.mcfpp.command.SourceStatement
import top.mcfpp.util.LogProcessor
import java.lang.reflect.Method

internal fun Function.Companion.replaceEmittedCommand(command: Command, index: Int, callerFrame: StackTraceElement?) {
    if (callerFrame != null) {
        val className = callerFrame.className
        val methodName = callerFrame.methodName
        val lineNumber = callerFrame.lineNumber
        val methods: Array<Method> = java.lang.Class.forName(className).declaredMethods
        for (method in methods) {
            if (method.name == methodName) {
                if (!method.isAnnotationPresent(InsertCommand::class.java)) {
                    LogProcessor.warn("(JVM)Function.addCommand() was called in a method without the @InsertCommand annotation. at $className.$methodName:$lineNumber\"")
                }
                break
            }
        }
    }
    if(this.equals(nullFunction)){
        LogProcessor.error("Unexpected command added to NullFunction")
        throw NullPointerException()
    }
    if (command.sources.isEmpty()) command.sources = currFunction.commands[index].sources.ifEmpty(SourceStatement::current)
    currFunction.commands[index] = command
}

internal fun Function.Companion.emitFunctionCommand(command: Command): Int {
    if (Project.config.debugInfo && !command.debugPointCaptured) {
        command.debugPoint = top.mcfpp.debug.DebugMetadata.capture()
        command.debugPointCaptured = true
    }
    if(this.equals(nullFunction)){
        LogProcessor.error("Unexpected command added to NullFunction")
        throw NullPointerException()
    }
    if (!currFunction.isReturned) {
        if (command !is Comment && command.sources.isEmpty()) command.sources = SourceStatement.current()
        currFunction.commands.add(command)
    }
    return currFunction.commands.size - 1
}

internal fun Function.Companion.emitFunctionComment(str: String, type: CommentLevel = CommentLevel.DEBUG) {
    if(type < Project.config.commentLevel) return
    if(this.equals(nullFunction)){
        LogProcessor.warn("Unexpected command added to NullFunction")
        throw NullPointerException()
    }
    if (!currFunction.isReturned) {
        currFunction.commands.add(Comment("#$str", type))
    }
}
