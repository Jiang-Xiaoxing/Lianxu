package app.lianxu.independent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

/** Keeps one conversation owner across Activity/ViewModel replacement while a reply is in flight. */
internal class ChatRunnerBinding private constructor(private val key:Pair<String,String>){
    companion object {
        private val bindings=mutableMapOf<Pair<String,String>,ChatRunnerBinding>()
        suspend fun refreshResearch(store:Store,vault:ModelVault) {
            bindings[store.databaseName to vault.statusNamespace]?.host?.refreshChat()
        }
        fun reading(store:Store,vault:ModelVault,role:String)=bindings[store.databaseName to vault.statusNamespace]?.host?.isReadingChat(role)==true
        fun acquire(store:Store,vault:ModelVault,client:TextChatClient,processing:ProcessingRepository,host:AppState):ChatRunnerBinding {
            val key=store.databaseName to vault.statusNamespace
            val binding=bindings.getOrPut(key){ChatRunnerBinding(key)}
            binding.host=host
            if(!binding::runner.isInitialized){
                binding.memory=MemoryEngine(binding.scope,processing,ModelAccess(vault),client,{withContext(Dispatchers.Main.immediate){bindings[key]?.host?.refreshChat()}})
                binding.runner=ConversationRunner(binding.scope,store,vault,client,processing,binding.memory,{bindings[key]?.host?.refreshChat()},
                    {bindings[key]?.host?.chatNotice(it)},{bindings[key]?.host?.settleCompanion()},displayReplies=true,ownForegroundRequests=true,
                    isReadingChat={role -> bindings[key]?.host?.isReadingChat(role) == true},
                    appInForeground={bindings[key]?.host?.chatHostLifecycle?.currentState?.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)==true},onIdle=binding::releaseIfDetached,
                    imageGenAccount=bindings[key]?.host?.imageGenAccount,imageGenRuntime=bindings[key]?.host?.imageGenRuntime,
                    onImageGenChanged={
                        withContext(Dispatchers.IO){bindings[key]?.host?.imageGenRuntime?.refresh()}
                        withContext(Dispatchers.Main.immediate){bindings[key]?.host?.refreshChat()}
                    })
            }
            return binding
        }
    }
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var host:AppState?=null
    lateinit var memory:MemoryEngine
        private set
    lateinit var runner:ConversationRunner
        private set
    fun detach(owner:AppState){
        if(host!==owner)return
        host=null
        releaseIfDetached()
    }
    private fun releaseIfDetached(){
        if(host==null&&!runner.hasActiveAttempts&&bindings[key]===this){bindings.remove(key);scope.cancel()}
    }
}
