package dev.stannybyte.tiledogs

import android.app.Application
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

/** User-led update panel plus one quiet public launch metadata check.
 * Downloads and installation always require explicit taps. */
internal class AppUpdateModel(application:Application):AndroidViewModel(application) {
    private val repo=if(BuildConfig.DEBUG)null else PublicUpdateRepository.parse(BuildConfig.PUBLIC_UPDATE_REPOSITORY)
    private val client=AppUpdateClient(application,repo)
    private val services=(application as TileDogsApplication).services
    private val installer=services.updateInstaller
    private val prefs=application.getSharedPreferences("tag-finder-updates",0)
    internal var visible by mutableStateOf(false)
        private set
    internal var stage by mutableStateOf(UpdateStage.CLEANING)
        private set
    internal var includePreviews by mutableStateOf(prefs.getBoolean("include-previews",false))
        private set
    internal var offer by mutableStateOf<UpdateOffer?>(null)
        private set
    internal var progress by mutableIntStateOf(0)
        private set
    internal var notice by mutableStateOf("")
        private set
    private var automaticOfferCode by mutableStateOf<Long?>(null)
    private var dismissedVersion by mutableLongStateOf(prefs.getLong("dismissed-version",0L))
    internal val bannerOffer:UpdateOffer? get()=if(!visible&&stage==UpdateStage.AVAILABLE&&
        offer?.versionCode==automaticOfferCode)
        AutomaticUpdatePolicy.banner(offer,BuildConfig.VERSION_CODE.toLong(),dismissedVersion) else null
    private var job:Job?=null
    private fun idle()=if(repo==null)UpdateStage.PRIVATE_CHANNEL else UpdateStage.IDLE
    private fun busy()=job?.isActive==true || stage in setOf(UpdateStage.CLEANING,UpdateStage.CHECKING,
        UpdateStage.DOWNLOADING,UpdateStage.PREPARING_INSTALL)

    init{
        // A successful update may kill the previous process; on the next
        // launch check only our own persisted OS session. Private builds
        // without a lease have no updater network or installation capability.
        job=viewModelScope.launch{
            try{
                stage=if(repo==null&&services.updateHandoff.current()==null){
                    client.startupCleanup()
                    idle()
                }else if(installer.reconcile())idle() else UpdateStage.PREVIOUS_HANDOFF
                val now=System.currentTimeMillis()
                val last=prefs.getLong("last-launch-check",0L)
                if(stage==UpdateStage.IDLE&&AutomaticUpdatePolicy.due(repo!=null,now,last)){
                    stage=UpdateStage.CHECKING
                    val found=try{
                        AutomaticUpdatePolicy.check(repo!=null,now,last,
                            rememberAttempt={prefs.edit().putLong("last-launch-check",it).apply()},
                            stableMetadata={client.check(includePreviews=false)})
                    }catch(e:CancellationException){
                        if(stage==UpdateStage.CHECKING)stage=idle()
                        throw e
                    }
                    // A pending installer state always wins over a late discovery.
                    if(stage==UpdateStage.CHECKING){
                        offer=found
                        automaticOfferCode=found?.versionCode
                        stage=if(found!=null)UpdateStage.AVAILABLE else idle()
                    }
                }
            }catch(e:CancellationException){throw e}
            catch(_:Exception){stage=UpdateStage.PREVIOUS_HANDOFF;notice="Couldn't verify previous installation."}
        }
        viewModelScope.launch { installer.event.collect{applyInstallEvent(it)} }
    }

    private fun applyInstallEvent(event:InstallEvent){
        val next=event.updateStage()?:return
        stage=next
        if(next==UpdateStage.FINISHED)offer=null
        notice=event.notice
    }

    /** A second cancel may return the same RECOVERY value. StateFlow correctly
     * suppresses equal events; explicitly project the returned state so the
     * panel cannot remain on its transient CLEANING spinner. */
    private suspend fun cancelPending(){
        installer.cancel()
        applyInstallEvent(installer.event.value)
    }
    internal fun open(){visible=true}
    internal fun dismissBanner(){
        val candidate=bannerOffer?:return
        dismissedVersion=maxOf(dismissedVersion,candidate.versionCode)
        prefs.edit().putLong("dismissed-version",dismissedVersion).apply()
        automaticOfferCode=null
    }
    internal fun downloadFromBanner(){
        if(bannerOffer==null)return
        automaticOfferCode=null
        visible=true
        download()
    }
    internal fun close(){
        visible=false
        if(stage==UpdateStage.CHECKING||stage==UpdateStage.DOWNLOADING)job?.cancel()
        // Until Android's installer returns, never delete an input file while
        // it could still be reading. A dropped process restores cleanup state.
    }
    internal fun previews(value:Boolean){
        if(busy()||stage in setOf(UpdateStage.READY,UpdateStage.PREVIOUS_HANDOFF,UpdateStage.CONFIRM_INSTALL,UpdateStage.INSTALLER_OPEN))return
        if(prefs.edit().putBoolean("include-previews",value).commit()){
            includePreviews=value;offer=null;automaticOfferCode=null;stage=idle();notice=""
        }else notice="Couldn't save update preference."
    }
    internal fun check(){
        if(repo==null){stage=UpdateStage.PRIVATE_CHANNEL;return}
        if(busy()||stage in setOf(UpdateStage.READY,UpdateStage.PREVIOUS_HANDOFF,UpdateStage.CONFIRM_INSTALL,UpdateStage.INSTALLER_OPEN))return
        offer=null;automaticOfferCode=null;notice="";stage=UpdateStage.CHECKING
        job=viewModelScope.launch{
            try{
                when(val result=client.check(includePreviews)){
                    UpdateCheck.PrivateChannel->stage=UpdateStage.PRIVATE_CHANNEL
                    UpdateCheck.NoNewerRelease->stage=UpdateStage.UP_TO_DATE
                    UpdateCheck.Unavailable->stage=UpdateStage.UNAVAILABLE
                    is UpdateCheck.Available->{offer=result.offer;stage=UpdateStage.AVAILABLE}
                }
            }catch(e:CancellationException){stage=idle();throw e}
            catch(_:Exception){stage=UpdateStage.UNAVAILABLE}
        }
    }
    internal fun download(){
        val candidate=offer?:return
        if(busy()||stage!=UpdateStage.AVAILABLE)return
        progress=0;notice="";stage=UpdateStage.DOWNLOADING
        job=viewModelScope.launch{
            try{
                client.download(candidate){percent->
                    withContext(kotlinx.coroutines.Dispatchers.Main.immediate){progress=percent}
                }
                stage=UpdateStage.READY
            }catch(e:CancellationException){
                withContext(NonCancellable){runCatching{client.clearDownload()}}
                stage=UpdateStage.AVAILABLE
                throw e
            }catch(_:Exception){
                withContext(NonCancellable){runCatching{client.clearDownload()}}
                stage=UpdateStage.AVAILABLE;notice="Download couldn't be verified. Try again."
            }
        }
    }
    /** Verify before reserving the coordinator's durable install lease.
     * Both main and widget commands use the same radio admission mutex. */
    internal fun install(canProceed:()->Boolean,openPermission:()->Boolean){
        val candidate=offer?:return
        if(!visible||busy()||stage!=UpdateStage.READY)return
        if(!canProceed()){notice="Stop any active or unconfirmed tracker sounds before updating.";return}
        if(!client.canInstall()){
            notice=if(openPermission())"Allow Tag Finder in Android's install settings, then return and tap Install."
            else "Android installation settings aren't available."
            return
        }
        stage=UpdateStage.PREPARING_INSTALL;notice=""
        job=viewModelScope.launch{
            var lease:UpdateHandoff?=null
            try{
                val file=client.verifiedInstallerFile(candidate)
                if(!visible||!canProceed()){
                    stage=UpdateStage.READY
                    notice="Installation paused. Return and tap Install again."
                    return@launch
                }
                lease=services.radio.beginInstallerHandoff(candidate.versionCode)
                if(lease==null){
                    stage=UpdateStage.READY
                    notice="Stop any active or unconfirmed tracker sounds before updating."
                    return@launch
                }
                if(!visible||!canProceed()){
                    withContext(NonCancellable){cancelPending()}
                    return@launch
                }
                installer.stageAndCommit(lease,candidate,file)
                applyInstallEvent(installer.event.value)
            }catch(e:CancellationException){
                if(lease!=null)withContext(NonCancellable){runCatching{cancelPending()}}
                throw e
            }catch(_:Exception){
                if(lease!=null)withContext(NonCancellable){runCatching{cancelPending()}}
                else{
                    withContext(NonCancellable){runCatching{client.clearDownload()}}
                    offer=null;stage=idle();notice="Couldn't verify the update. Check again."
                }
            }
        }
    }
    internal fun confirm(launchInstaller:(Intent)->Boolean){
        if(!visible||busy()||stage!=UpdateStage.CONFIRM_INSTALL)return
        job=viewModelScope.launch{
            if(!client.canInstall()){
                cancelPending()
                return@launch
            }
            val prompt=installer.takeConfirmation()
            if(prompt==null||!launchInstaller(prompt)){
                installer.confirmationFailed()
                applyInstallEvent(installer.event.value)
            }
        }
    }
    internal fun discard(){
        if(busy()||stage !in setOf(UpdateStage.PREVIOUS_HANDOFF,UpdateStage.READY,
                UpdateStage.CONFIRM_INSTALL,UpdateStage.INSTALLER_OPEN))return
        val pending=stage!=UpdateStage.READY
        stage=UpdateStage.CLEANING
        job=viewModelScope.launch{
            try{
                if(pending)cancelPending()
                else{
                    client.clearDownload();offer=null;stage=idle();notice="Temporary installer removed."
                }
            }catch(e:CancellationException){throw e}
            catch(_:Exception){stage=UpdateStage.PREVIOUS_HANDOFF;notice="Couldn't cancel the installer. Try again."}
        }
    }

}

@Composable internal fun AppUpdatesDialog(model:AppUpdateModel,install:()->Unit,confirm:()->Unit){
    if(!model.visible)return
    val stage=model.stage
    val offer=model.offer
    AlertDialog(onDismissRequest=model::close,title={Text("App updates")},
        text={Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
            Text("Installed: "+BuildConfig.VERSION_NAME,fontSize=13.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
            when(stage){
                UpdateStage.PRIVATE_CHANNEL->Text("No public update channel is configured for this private build. Use your authorised signed APK for updates.")
                UpdateStage.CLEANING->CircularProgressIndicator()
                UpdateStage.CHECKING-> { Text("Checking GitHub releases…");LinearProgressIndicator(Modifier.fillMaxWidth()) }
                UpdateStage.UP_TO_DATE->Text("No newer update is available on this channel.")
                UpdateStage.UNAVAILABLE->Text("No verified update is available right now. The existing app still works.")
                UpdateStage.AVAILABLE->offer?.let{
                    Text("Version ${it.versionName}"+if(it.preview)" · Preview" else "")
                    Text("${(it.asset.size+524288)/1048576} MB · Signed update required",fontSize=13.sp)
                }
                UpdateStage.DOWNLOADING->{Text("Downloading… ${model.progress}%");LinearProgressIndicator(progress={model.progress/100f},modifier=Modifier.fillMaxWidth())}
                UpdateStage.READY->Text("Update verified. Android will ask you to confirm installation; your trackers remain saved.")
                UpdateStage.PREPARING_INSTALL->Text("Preparing the verified update…")
                UpdateStage.CONFIRM_INSTALL->Text("Continue to Android's confirmation prompt. Ring is paused until the update finishes or is cancelled; Stop remains available.")
                UpdateStage.INSTALLER_OPEN->Text("Check Android's installation prompt. Ring is paused until the update finishes or is cancelled.")
                UpdateStage.PREVIOUS_HANDOFF->Text("An earlier installation may still be pending. Cancel it here before ringing again.")
                UpdateStage.FINISHED->Unit
                UpdateStage.IDLE->Text("Check for updates from Tag Finder's signed release channel.")
            }
            if(stage in setOf(UpdateStage.IDLE,UpdateStage.UP_TO_DATE,UpdateStage.UNAVAILABLE,UpdateStage.AVAILABLE,UpdateStage.FINISHED)){
                Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(model.includePreviews,model::previews)
                    Text("Include preview releases",fontSize=14.sp)
                }
            }
            if(model.notice.isNotBlank())Text(model.notice,fontSize=13.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }},
        confirmButton={
            when(stage){
                UpdateStage.IDLE,UpdateStage.UP_TO_DATE,UpdateStage.UNAVAILABLE,UpdateStage.FINISHED->
                    TextButton(model::check){Text("Check for updates")}
                UpdateStage.AVAILABLE->TextButton(model::download){Text("Download")}
                UpdateStage.READY->TextButton(install){Text("Install")}
                UpdateStage.CONFIRM_INSTALL->TextButton(confirm){Text("Continue to install")}
                UpdateStage.PREVIOUS_HANDOFF->TextButton(model::discard){Text("Cancel installation")}
                else->Unit
            }
        },dismissButton={
            if(stage==UpdateStage.READY)TextButton(model::discard){Text("Discard download")}
            else if(stage in setOf(UpdateStage.CONFIRM_INSTALL,UpdateStage.INSTALLER_OPEN))
                TextButton(model::discard){Text("Cancel installation")}
            else TextButton(model::close){Text(if(stage in setOf(UpdateStage.CHECKING,UpdateStage.DOWNLOADING))"Cancel" else "Close")}
        })
}
