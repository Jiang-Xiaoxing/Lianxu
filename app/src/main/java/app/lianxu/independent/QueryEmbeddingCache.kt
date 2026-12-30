package app.lianxu.independent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One foreground attempt only. Caches query vectors, never document validity or credentials. */
internal class QueryEmbeddingCache {
    private data class Key(val stamp:String,val text:String)
    private val values=mutableMapOf<Key,DoubleArray>()
    private val mutex=Mutex()
    /** Read-only snapshot lookup; never triggers network calls or waits on the embedding mutex. */
    fun peek(stamp:String,text:String):DoubleArray? = synchronized(values){
        values[Key(stamp,text)]?.copyOf()
    }
    suspend fun vector(credential:ModelCredential,text:String,timeout:Int,client:MemoryEmbeddingClient):DoubleArray=mutex.withLock {
        currentCoroutineContext().ensureActive()
        val key=Key(credential.stamp,text)
        synchronized(values){values[key]?.copyOf()}?.let{return@withLock it}
        val value=client.embed(credential,listOf(text),timeout).single()
        currentCoroutineContext().ensureActive()
        require(MemoryVectorIndex.valid(value))
        synchronized(values){values[key]=value.copyOf()}
        value.copyOf()
    }
}
