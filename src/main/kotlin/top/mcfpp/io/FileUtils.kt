package top.mcfpp.io

import java.util.zip.ZipFile
import top.mcfpp.util.LogProcessor
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.jar.JarEntry
import java.util.jar.JarFile

object FileUtils {


    /**
     * 删除原有的数据包中的全部内容。
     * @param directory 文件或文件夹
     */
    fun delAllFile(directory: File) {
        if (!directory.isDirectory) {
            directory.delete()
        } else {
            val files: Array<out File>? = directory.listFiles()
            // 空文件夹
            if (files!!.isEmpty()) {
                directory.delete()
                return
            }
            // 删除子文件夹和子文件
            for (file in files) {
                if (file.isDirectory) {
                    delAllFile(file)
                } else {
                    file.delete()
                }
            }

            // 删除文件夹本身
            directory.delete()
        }
    }

    fun copyAllFiles(sourcePath: String, targetPath: String) {
        val source = File(sourcePath)
        val target = File(targetPath)
        if (!source.exists()) throw FileNotFoundException("Source file not found: $sourcePath")
        if (!source.isDirectory) throw IllegalArgumentException("Source path is not a directory: $sourcePath")
        if (!target.exists()) target.mkdirs()
        source.listFiles()?.forEach { file ->
            val targetFile = File(target, file.name)
            if (file.isDirectory) {
                copyAllFiles(file.absolutePath, targetFile.absolutePath)
            } else {
                file.copyTo(targetFile, overwrite = true)
            }
        }
    }


    fun extractFolderFromInner(folderInJar: String, outputDir: String) {
        BuiltinResourcePack.open(DatapackCreator::class.java.classLoader)?.let { pack ->
            val names = pack.names.filter { it.startsWith("$folderInJar/") || it == folderInJar }
            if (names.isNotEmpty()) {
                names.forEach { name ->
                    val output = Paths.get(outputDir).resolve(name.removePrefix(folderInJar).trimStart('/'))
                    Files.createDirectories(output.parent)
                    Files.write(output, pack.read(name))
                }
                return
            }
        }
        val f = File(DatapackCreator::class.java.getProtectionDomain().codeSource.location.toURI())
        if(!f.isFile){
            val source = File("src/main/resources/$folderInJar")
            if (source.isDirectory) copyAllFiles(source.path, outputDir)
            return
        }
        JarFile(f).use { jarFile ->
            jarFile.stream()
                .filter { entry: JarEntry ->
                    (entry.name.startsWith("$folderInJar/") || entry.name == folderInJar) && !entry.isDirectory
                }
                .forEach { entry: JarEntry ->
                    try {
                        //LogProcessor.debug("Extracting $entry.name to $outputDir")
                        jarFile.getInputStream(entry).use {stream ->
                            val relativeName = entry.name.substring(folderInJar.length).trimStart('/')
                            val outputPath = Paths.get(outputDir).resolve(relativeName)
                            Files.createDirectories(outputPath.parent)
                            Files.copy(stream, outputPath, StandardCopyOption.REPLACE_EXISTING)
                        }
                    } catch (e: IOException) {
                        LogProcessor.error("Error extracting $entry.name to $outputDir")
                        e.printStackTrace()
                    }
                }
        }
    }

    fun extractFileFromInner(fileInJar: String, outputFile: String) {
        // 尝试从 ClassLoader 获取资源
        val inputStream: InputStream? = DatapackCreator::class.java.classLoader.getResourceAsStream(fileInJar)
            ?: BuiltinResourcePack.open(DatapackCreator::class.java.classLoader)?.let { pack ->
                if (fileInJar in pack.names) pack.read(fileInJar).inputStream() else null
            }
            ?: run {
                // 如果资源不存在，尝试从文件系统加载
                val file = File(fileInJar)
                if (file.exists()) file.inputStream() else null
            }

        // 如果资源仍未找到，抛出异常
        inputStream ?: throw FileNotFoundException("File $fileInJar not found in JAR or file system.")

        // 确保目标目录存在，并将文件写入目标路径
        inputStream.use { input ->
            val outputPath = Paths.get(outputFile)
            Files.createDirectories(outputPath.parent) // 确保目标目录存在
            Files.copy(input, outputPath, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun ZipFile.extractTo(sourceDir: String, targetDir: String) {
        val outputDir = File(targetDir).toPath().toAbsolutePath().normalize()
        Files.createDirectories(outputDir)

        entries().asSequence()
            .filter { it.name.startsWith("$sourceDir/") }
            .forEach { entry ->
                val relative = entry.name.removePrefix("$sourceDir/")
                val outputPath = outputDir.resolve(relative).normalize()
                require(outputPath.startsWith(outputDir)) { "Zip entry escapes target directory: ${entry.name}" }
                if (entry.isDirectory) {
                    Files.createDirectories(outputPath)
                } else {
                    outputPath.parent?.let { Files.createDirectories(it) }
                    getInputStream(entry).use { input ->
                        Files.copy(input, outputPath, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            }
    }


}
