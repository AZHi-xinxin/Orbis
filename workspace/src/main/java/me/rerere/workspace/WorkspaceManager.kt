package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class WorkspaceManager(
    private val baseDir: File,
    private val config: WorkspaceConfig = WorkspaceConfig(),
    private val shellRunner: WorkspaceShellRunner = HostShellRunner(),
    private val bindMounts: List<WorkspaceBindMount> = emptyList(),
) {
    private val fileSystem = WorkspaceFileSystem(config)
    private val nativeFiles by lazy { WorkspaceNativeFiles(requireNotNull(baseDir.parentFile)) }

    // 按 target 长度降序, 保证 /a/b 优先于 /a 匹配
    private val sortedBindMounts = bindMounts.sortedByDescending { it.target.trimEnd('/').length }

    init {
        baseDir.mkdirs()
    }

    fun ensureWorkspace(root: String): File {
        val dir = workspaceDir(root)
        filesDir(root).mkdirs()
        linuxDir(root).mkdirs()
        tempDir(root).mkdirs()
        return dir
    }

    /** AI configuration needs a native files directory, not a downloaded Linux environment. */
    fun prepareNativeWorkspace(root: String) {
        val anchor = requireNotNull(baseDir.parentFile).absoluteFile.toPath().normalize()
        val directory = filesDir(root).absoluteFile.toPath().normalize()
        require(directory.startsWith(anchor) && directory != anchor) { "workspace_path_denied" }
        nativeFiles.ensureDirectory(anchor.relativize(directory).map { it.toString() })
    }

    fun workspaceDir(root: String): File {
        requireValidRoot(root)
        return File(baseDir, root)
    }

    fun filesDir(root: String): File = File(workspaceDir(root), FILES_DIR)

    fun linuxDir(root: String): File = File(workspaceDir(root), LINUX_DIR)

    fun tempDir(root: String): File = File(workspaceDir(root), TEMP_DIR)

    fun hasRootfs(root: String): Boolean = File(linuxDir(root), "bin/sh").isFile

    fun deleteWorkspace(root: String): Boolean = workspaceDir(root).deleteRecursively()

    fun listFiles(
        root: String,
        path: String = "",
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): List<WorkspaceFileEntry> =
        fileSystem.list(areaDir(root, area), path)

    fun readText(
        root: String,
        path: String,
        charset: Charset = StandardCharsets.UTF_8,
    ): String = fileSystem.readText(filesDir(root), path, charset)

    fun writeText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry = fileSystem.writeText(filesDir(root), path, text, overwrite, charset)

    fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        val areaRoot = areaDir(root, area)
        val targetPath = if (destinationPath.isBlank()) fileName else "$destinationPath/$fileName"
        return fileSystem.importBytes(areaRoot, targetPath, inputStream)
    }

    fun fileSize(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Long {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file.length()
    }

    fun resolveFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): File {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file
    }

    fun exportFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        outputStream: OutputStream,
    ) {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /**
     * 把 Rootfs 内的绝对路径映射到宿主机上的真实文件。
     *
     * bind mount 的 source 本身就是 Android 侧的普通目录, 因此 /skills 这类挂载路径
     * 可以直接用文件 IO 访问, 无需经过 PRoot; 只是 Rootfs 目录里对应位置是个空挂载点,
     * 按 [WorkspaceStorageArea.LINUX] 解析必然落空。
     */
    fun resolveRootfsPath(root: String, path: String): RootfsLocation {
        val trimmed = path.trim().trimEnd('/').ifBlank { "/" }
        require(trimmed.startsWith("/")) { "Rootfs path must be absolute: $path" }

        sortedBindMounts.forEach { mount ->
            val target = mount.target.trimEnd('/')
            if (trimmed == target) return RootfsLocation(mount.source, "")
            if (trimmed.startsWith("$target/")) {
                return RootfsLocation(mount.source, trimmed.removePrefix("$target/"))
            }
        }

        if (trimmed == ROOTFS_WORKSPACE_DIR || trimmed.startsWith("$ROOTFS_WORKSPACE_DIR/")) {
            return RootfsLocation(
                rootDir = filesDir(root),
                relativePath = trimmed.removePrefix(ROOTFS_WORKSPACE_DIR).trimStart('/'),
            )
        }

        // 内核伪文件系统: 显式拒绝, 而不是回落到一个必然读不到的物理路径
        KERNEL_FS_MOUNTS.firstOrNull { trimmed == it || trimmed.startsWith("$it/") }?.let {
            error("$it is a kernel filesystem and cannot be read as a file, use workspace_shell instead")
        }

        return RootfsLocation(linuxDir(root), trimmed.trimStart('/'))
    }

    fun rootfsFileSize(root: String, path: String): Long =
        resolveRootfsFile(root, path).also { it.requireReadableFile(path) }.length()

    fun readNativeChunk(root: String, path: String, offset: Long, maxBytes: Int, revision: String? = null): WorkspaceFileChunk =
        nativeFiles.readChunk(nativePath(root, path), offset, maxBytes, revision)

    fun readNativeBytes(root: String, path: String, maxBytes: Int = WorkspaceNativeFiles.MAX_FILE_BYTES): ByteArray =
        nativeFiles.readBytes(nativePath(root, path), maxBytes)

    /** Lists the same host-backed mounts used by native reads, without requiring a Linux shell. */
    fun listNativeFiles(root: String, path: String): List<WorkspaceFileEntry> {
        if(path == "/skills" || path.startsWith("/skills/")) {
            check(sortedBindMounts.any { mount ->
                val target=mount.target.trimEnd('/')
                path==target || path.startsWith("$target/")
            }) { "Skill library is not mounted" }
        }
        nativePath(root, path) // Validate the absolute path and host anchor before mapping it.
        val location = resolveRootfsPath(root, path)
        return fileSystem.list(location.rootDir, location.relativePath)
    }

    /** Only a bound workspace artifact, never an arbitrary app-private file or upload alias. */
    fun readNativeAudio(root: String, path: String): ByteArray {
        require(path.startsWith("/workspace/")) { "workspace_path_denied" }
        return nativeFiles.readBytes(nativePath(root, path), 32 * 1024 * 1024)
    }

    /** Bounded read of a PDF under `/workspace/` or `/upload/` for native MuPDF inspection. */
    fun readNativePdf(root: String, path: String, maxBytes: Int = 64 * 1024 * 1024): ByteArray {
        require(path.startsWith("/workspace/") || path.startsWith("/upload/")) { "workspace_pdf_path_denied" }
        return nativeFiles.readBytes(nativePath(root, path), maxBytes)
    }

    fun copyNativeSubmission(root:String,path:String,output:java.io.OutputStream) {
        require(path.startsWith("/workspace/") && path.endsWith(".zip",ignoreCase=true)) { "workspace_submission_path_denied" }
        nativeFiles.copyBounded(nativePath(root,path),output,128L*1024*1024)
    }

    fun writeNativeText(root: String, path: String, text: String, overwrite: Boolean, trace: (String)->Unit = {}): WorkspaceFileEntry {
        trace("path")
        val stat = nativeFiles.writeText(nativePath(root, path, write = true), text, overwrite, trace)
        return WorkspaceFileEntry(path, path.substringAfterLast('/'), false, stat.size, stat.updatedAt)
    }

    fun updateNativeText(root: String, path: String, update: (String) -> String): WorkspaceTextUpdate =
        nativeFiles.updateText(nativePath(root, path, write = true), update)

    /** The caller has obtained approval for this exact edit, including an upload copy. */
    fun writeApprovedNativeText(root: String, path: String, text: String, overwrite: Boolean): WorkspaceFileEntry {
        val stat = nativeFiles.writeText(nativePath(root, path, write = true, approvedWrite = true), text, overwrite)
        return WorkspaceFileEntry(path, path.substringAfterLast('/'), false, stat.size, stat.updatedAt)
    }

    fun updateApprovedNativeText(root: String, path: String, update: (String) -> String): WorkspaceTextUpdate =
        nativeFiles.updateText(nativePath(root, path, write = true, approvedWrite = true), update)

    private fun nativePath(root: String, path: String, write: Boolean = false, approvedWrite: Boolean = false): List<String> {
        requireValidRoot(root)
        require(validWorkspaceComponent(root)) { "workspace_path_denied" }
        require(path.startsWith('/') && path.length <= 4096 && path.substring(1).split('/').all(::validWorkspaceComponent)) {
            "workspace_path_denied"
        }
        require(!write || approvedWrite || (path != "/upload" && !path.startsWith("/upload/"))) { "workspace_upload_read_only" }
        val location = resolveRootfsPath(root, path)
        // Lexical mapping only. The descriptor backend rejects symlinks component-by-component.
        val anchor = requireNotNull(baseDir.parentFile).absoluteFile.toPath().normalize()
        val directory = location.rootDir.absoluteFile.toPath().normalize()
        require(directory.startsWith(anchor) && directory != anchor) { "workspace_path_denied" }
        return anchor.relativize(directory).map { it.toString() } + location.relativePath.split('/').filter { it.isNotEmpty() }
    }

    fun exportRootfsFile(root: String, path: String, outputStream: OutputStream) {
        val file = resolveRootfsFile(root, path)
        file.requireReadableFile(path)
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    private fun resolveRootfsFile(root: String, path: String): File {
        val location = resolveRootfsPath(root, path)
        return fileSystem.resolve(location.rootDir, location.relativePath)
    }

    private fun File.requireReadableFile(path: String) {
        require(exists()) { "File does not exist: $path" }
        require(isFile) { "Path is not a file: $path" }
    }

    fun deleteFile(
        root: String,
        path: String,
        recursive: Boolean = false,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Boolean =
        fileSystem.delete(areaDir(root, area), path, recursive)

    fun moveFile(root: String, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry =
        fileSystem.move(filesDir(root), source, target, overwrite)

    fun glob(root: String, pattern: String, path: String = ""): List<WorkspaceFileEntry> =
        fileSystem.glob(filesDir(root), pattern, path)

    fun grep(
        root: String,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> =
        fileSystem.grep(filesDir(root), query, path, regex, ignoreCase, includeGlob)

    fun executeCommand(
        root: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
    ): WorkspaceCommandResult {
        require(command.isNotBlank()) { "Command is required" }
        val workingDir = fileSystem.resolve(filesDir(root), cwd)
        require(workingDir.exists()) { "Working directory does not exist: $cwd" }
        require(workingDir.isDirectory) { "Working path is not a directory: $cwd" }

        return shellRunner.execute(
            WorkspaceShellContext(
                root = root,
                command = command,
                cwd = cwd,
                filesDir = filesDir(root),
                linuxDir = linuxDir(root),
                tempDir = tempDir(root),
                workingDir = workingDir,
                timeoutMillis = timeoutMillis,
                stdin = stdin,
                bindMounts = bindMounts,
            )
        )
    }

    fun startSessionProcess(root: String, command: String, cwd: String = ""): Process {
        require(command.isNotBlank()) { "Command is required" }
        check(hasRootfs(root)) { "workspace_rootfs_missing" }
        val workingDir = fileSystem.resolve(filesDir(root), cwd)
        require(workingDir.isDirectory) { "workspace_cwd_missing" }
        return shellRunner.startProcess(WorkspaceShellContext(root, command, cwd, filesDir(root),
            linuxDir(root), tempDir(root), workingDir, Long.MAX_VALUE, bindMounts = bindMounts))
    }

    private fun requireValidRoot(root: String) {
        require(root.matches(ROOT_NAME_REGEX)) {
            "Invalid workspace root name: $root"
        }
    }

    private fun areaDir(root: String, area: WorkspaceStorageArea): File = when (area) {
        WorkspaceStorageArea.FILES -> filesDir(root)
        WorkspaceStorageArea.LINUX -> linuxDir(root)
    }

    fun cleanupAllTempDirs() {
        val roots = baseDir.listFiles()?.filter { it.isDirectory } ?: return
        for (dir in roots) {
            val root = dir.name
            if (!root.matches(ROOT_NAME_REGEX)) continue
            // PRoot temp files
            tempDir(root).let { if (it.exists()) it.deleteRecursively() }
            // Rootfs /tmp and /var/tmp
            File(linuxDir(root), "tmp").let { if (it.exists()) it.deleteRecursively() }
            File(linuxDir(root), "var/tmp").let { if (it.exists()) it.deleteRecursively() }
        }
    }

    companion object {
        private const val FILES_DIR = "files"
        private const val LINUX_DIR = "linux"
        private const val TEMP_DIR = "tmp"
        const val DEFAULT_COMMAND_TIMEOUT_MS = 30_000L

        /** Rootfs 内工作区文件区的挂载点 */
        const val ROOTFS_WORKSPACE_DIR = "/workspace"

        /** 由宿主机透传的内核伪文件系统, 只能通过 shell 访问 */
        val KERNEL_FS_MOUNTS = listOf("/dev", "/proc", "/sys")

        private val ROOT_NAME_REGEX = Regex("[A-Za-z0-9._-]+")
    }
}

/** Rootfs 内绝对路径在宿主机上的落点 */
data class RootfsLocation(
    val rootDir: File,
    val relativePath: String,
)
