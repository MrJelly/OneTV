package com.tvbridge.app

import java.io.File
import java.io.IOException

/** Only completed transfers belong in the shared, user-visible received directory. */
internal class TransferFiles(private val root: File) {
    companion object {
        private val oldUpload=Regex("""[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}\.part""")
        private val updateName=Regex("""one-(update|gecko)-[a-f0-9]{64}-[0-9]+\.part(?:\.validator)?""")
        fun visible(name:String)=!name.endsWith(".part")&&!updateName.matches(name)
    }

    private fun directory(name:String)=File(root,name).apply {
        check(isDirectory||mkdirs()||isDirectory){"无法创建传输目录"}
    }

    val received=directory("received")
    fun prepareUploads():File {
        received.listFiles{_,name->oldUpload.matches(name)}?.forEach{it.delete()}
        val uploads=directory("uploads")
        val staleBefore=System.currentTimeMillis()-24*60*60*1000L
        uploads.listFiles{f->oldUpload.matches(f.name)&&f.lastModified()<staleBefore}?.forEach{it.delete()}
        return uploads
    }

    // Called under the updater's download lock. Never clean the other product's active pair.
    fun updatePartial(kind:String,digest:String,size:Long):File {
        val name="one-$kind-$digest-$size.part"
        require(updateName.matches(name))
        val updates=directory("updates")
        val partial=File(updates,name)
        val old=File(received,name)
        val oldMarker=File(received,"$name.validator")
        val marker=File(updates,oldMarker.name)
        if(old.isFile&&!partial.exists()){
            if(!old.renameTo(partial))throw IOException("无法迁移未完成的更新")
            if(oldMarker.isFile&&!oldMarker.renameTo(marker))oldMarker.delete()
        }
        for(dir in listOf(received,updates)){
            dir.listFiles{file->
                file!=partial&&file!=marker&&file.name.startsWith("one-$kind-")&&updateName.matches(file.name)
            }?.forEach{it.delete()}
        }
        if(partial.length()>size)partial.delete()
        if(!partial.exists())marker.delete()
        return partial
    }
}
