package com.tvbridge.app

import java.io.File

/** Only One-owned regenerable files and abandoned temporary work are eligible. */
internal object CacheFiles {
    private val active=hashSetOf<File>()

    fun workRoot(files:File):File=File(files,"cache-work").apply {
        check(isDirectory||mkdirs()||isDirectory){"无法创建临时工作目录"}
    }

    @Synchronized fun subscription(root:File):File =
        File.createTempFile("subscription-",".m3u",root).also{active.add(it.canonicalFile)}

    @Synchronized fun wallpaper(root:File):File {
        val file=File(root,"wallpaper-draft-${java.util.UUID.randomUUID()}")
        check(file.mkdir()) { "无法创建背景缓存" }
        active.add(file.canonicalFile)
        return file
    }

    @Synchronized fun release(file:File) { active.remove(file.canonicalFile) }

    @Synchronized fun bytes(root:File?,remove:Boolean=false):Long {
        if(root==null)return 0L
        val base=runCatching{root.canonicalFile}.getOrNull()?:return 0L
        fun visit(file:File):Long {
            // Do not follow links into another directory, including links inside old drafts.
            val canonical=runCatching{file.canonicalFile}.getOrNull()?:return 0L
            if(canonical!=file.absoluteFile || canonical in active)return 0L
            if(file.isDirectory){
                val bytes=file.listFiles().orEmpty().sumOf{visit(it)}
                if(remove)file.delete()
                return bytes
            }
            if(!file.isFile)return 0L
            val size=file.length().coerceAtLeast(0L)
            return if(!remove||file.delete())size else 0L
        }
        return base.listFiles().orEmpty().sumOf{file->
            when {
                file.name.startsWith("subscription-")&&file.name.endsWith(".m3u")&&file.isFile ->visit(file)
                file.name.startsWith("wallpaper-draft-")&&file.isDirectory ->visit(file)
                else ->0L
            }
        }
    }
}
