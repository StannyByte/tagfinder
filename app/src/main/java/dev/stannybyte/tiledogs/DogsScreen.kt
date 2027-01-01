package dev.stannybyte.tiledogs

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.border
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date
import kotlin.math.cos
import kotlin.math.sin

private val cardShape=RoundedCornerShape(12.dp)
private val buttonShape=RoundedCornerShape(10.dp)
private val managePanelShape=RoundedCornerShape(14.dp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DogsScreen(
    model:DogsModel,
    secure:(Boolean)->Unit,
    scan:()->Unit,
    refreshIfAllowed:(Boolean)->Unit,
    operate:(DogDisplay,RingAction)->Unit,
    afterSetup:()->Unit,
    pickPhoto:(String)->Unit,
    copyDiagnostics:(String)->Unit,
    shareDiagnostics:(String)->Unit,
    shareOwnerCard:(String)->Unit={},
    enableBluetooth:()->Unit,
    openAppSettings:()->Unit,
    openUpdates:()->Unit,
    updateAvailable:UpdateOffer?=null,
    downloadUpdate:()->Unit={},
    dismissUpdate:()->Unit={},
    alertAction:(DogDisplay,AlertKind,Boolean)->Unit={_,_,_->},
) {
    var setupOpen by remember { mutableStateOf(false) }
    var mapTab by rememberSaveable { mutableStateOf(false) }
    var mapSelectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val screenContext=LocalContext.current
    val layoutPrefs=remember { screenContext.getSharedPreferences("tag-finder-layout",android.content.Context.MODE_PRIVATE) }
    var grid by remember { mutableStateOf(layoutPrefs.getBoolean("grid",false)) }
    var compactList by remember { mutableStateOf(layoutPrefs.getBoolean("compact-list",false)) }
    var organising by remember { mutableStateOf(false) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var managing by remember { mutableStateOf<String?>(null) }
    var details by rememberSaveable { mutableStateOf<String?>(null) }
    var rename by remember { mutableStateOf<DogDisplay?>(null) }
    var ownerCardId by remember { mutableStateOf<String?>(null) }
    var ringtonePicker by remember { mutableStateOf<DogDisplay?>(null) }
    var ringtoneConfirm by remember { mutableStateOf<RingtoneSongChoice?>(null) }
    var sharingPicker by remember { mutableStateOf<DogDisplay?>(null) }
    var alertPicker by remember { mutableStateOf<DogDisplay?>(null) }
    var reversePicker by remember { mutableStateOf<DogDisplay?>(null) }
    var connectionSettings by remember { mutableStateOf(false) }
    var removal by remember { mutableStateOf<DogDisplay?>(null) }
    var hidePicker by remember { mutableStateOf<DogDisplay?>(null) }
    var hiddenOpen by remember { mutableStateOf(false) }
    var batteryReplacementPicker by remember { mutableStateOf<DogDisplay?>(null) }
    var discard by remember { mutableStateOf<DogDisplay?>(null) }
    var diagnostics by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    var appearanceOpen by remember { mutableStateOf(false) }
    val appearance = CurrentAppearance
    val saveAppearance = appearanceSetter()
    val focusTint = Focus
    var about by remember { mutableStateOf(false) }
    var license by remember { mutableStateOf(false) }
    var basemapAllowed by remember { mutableStateOf(EmbeddedBasemapPolicy.consent(screenContext)) }
    var tileNotice by remember { mutableStateOf("") }
    var clearingTiles by remember { mutableStateOf(false) }
    var showTileConsent by remember { mutableStateOf(false) }
    fun revokeBasemap() {
        // Stop in-flight requests first; never claim a failed revocation succeeded.
        val saved=EmbeddedBasemapPolicy.setConsent(screenContext,false)
        basemapAllowed=false
        clearingTiles=true
        tileNotice=if(saved) "" else "Could not save the basemap preference; requests stopped."
        EmbeddedBasemapPolicy.clear(screenContext){cleared->
            clearingTiles=false
            if(!cleared)tileNotice="Basemap requests stopped. Could not confirm cache cleanup."
            else if(saved)tileNotice="Basemap disabled."
        }
    }
    LaunchedEffect(model.mapEnabled){
        if(!model.mapEnabled && basemapAllowed)revokeBasemap()
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit){while(true){delay(1000);now=System.currentTimeMillis()}}
    val dogs=model.dogs
    val hiddenDogs=model.hiddenDogs
    val hasTrackers=dogs.isNotEmpty()||hiddenDogs.isNotEmpty()
    val choices=model.accountChoices
    val setup=!model.loading && (!hasTrackers||setupOpen||choices.isNotEmpty())
    val mapSignIn=!setup && mapTab && model.mapNeedsSignIn && model.mapEnabled
    SideEffect{secure((setup&&choices.isEmpty())||mapSignIn||sharingPicker!=null)}
    DisposableEffect(Unit){onDispose{secure(false)}}
    // Profiles may become available while the independent cached Map load
    // is still running. Recheck immediately when loading completes, rather
    // than missing the first eligible foreground scan until the next tick.
    // Assignment changes use the existing pacing; deliberate navigation
    // below requests a priority check only once.
    LaunchedEffect(dogs.map{it.id to it.assignmentRevision}.toSet(),setup,model.loading){
        if(!model.loading&&!setup&&dogs.isNotEmpty())refreshIfAllowed(false)
    }
    fun openDetails(id:String){
        if(details!=id){details=id;refreshIfAllowed(true)}
    }
    fun closeDetails(){
        if(details!=null){details=null;refreshIfAllowed(true)}
    }
    fun selectTab(map:Boolean){
        if(mapTab!=map){mapTab=map;refreshIfAllowed(true)}
    }
    val trackerRefreshEnabled=!setup&&!model.loading&&!mapTab
    val refreshState=rememberPullToRefreshState()
    val setupTitle=if(model.replacement!=null)"Replace tracker" else if(!hasTrackers)"Tag Finder" else "Add trackers"

    if(settingsOpen){
        BackHandler{settingsOpen=false}
        SettingsScreen(
            model=model,
            appearance=appearance,
            grid=grid,
            compactList=compactList,
            basemapAllowed=basemapAllowed,
            clearingTiles=clearingTiles,
            tileNotice=tileNotice,
            onBack={settingsOpen=false},
            onOrganise={organising=true},
            onHidden={hiddenOpen=true},
            onAppearance={appearanceOpen=true},
            onRingSettings={settings=true},
            onConnectionMode={connectionSettings=true},
            onCheckNearby={settingsOpen=false;scan()},
            onDiagnostics={diagnostics=true},
            onToggleBasemap={if(basemapAllowed)revokeBasemap() else showTileConsent=true},
            onMapSignOut={model.mapSignOut()},
            onDisableMap={if(basemapAllowed)revokeBasemap();model.disableMap()},
            onAbout={about=true},
            modifier=Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                .safeDrawingPadding().padding(horizontal=16.dp))
    } else {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding().padding(horizontal=16.dp)) {
        Row(Modifier.fillMaxWidth().height(58.dp),verticalAlignment=Alignment.CenterVertically){
            Text(if(setup)setupTitle else if(mapTab)"Map" else "Trackers",fontSize=22.sp,
                fontWeight=FontWeight.SemiBold,modifier=Modifier.weight(1f))
            if(setup&&hasTrackers)TextButton({model.closeSetup();setupOpen=false},enabled=!model.authBusy){Text("Close",color=Focus)}
            else if(!setup){
                if(!mapTab&&!model.loading&&dogs.isNotEmpty())IconButton({
                    val next=!grid
                    if(layoutPrefs.edit().putBoolean("grid",next).commit())grid=next
                    else model.message="Couldn't save layout."
                },modifier=Modifier.semantics{contentDescription=if(grid)"Switch to list layout" else "Switch to grid layout"}){
                    LayoutIcon(grid)
                }
                IconButton({model.prepareEnrollment();setupOpen=true},enabled=!model.loading&&!model.mutationBusy,
                    modifier=Modifier.semantics{contentDescription="Add trackers"}){
                    Canvas(Modifier.size(22.dp)){val w=2.dp.toPx();drawLine(focusTint,Offset(size.width/2,2f),Offset(size.width/2,size.height-2f),w);drawLine(focusTint,Offset(2f,size.height/2),Offset(size.width-2f,size.height/2),w)}
                }
                IconButton({settingsOpen=true},modifier=Modifier.semantics{contentDescription="Settings"}){
                    SettingsIcon(Focus)
                }
            }
        }
        updateAvailable?.let{candidate->
            Surface(shape=cardShape,color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.fillMaxWidth().padding(bottom=8.dp)){
                Column(Modifier.padding(horizontal=12.dp,vertical=6.dp)){
                    Text("Update available · ${candidate.versionName}",fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.End){
                        TextButton(dismissUpdate){Text("Dismiss")}
                        TextButton(downloadUpdate){Text("Download",color=Focus,fontWeight=FontWeight.SemiBold)}
                    }
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().pullToRefresh(
            isRefreshing=model.refreshing&&trackerRefreshEnabled,state=refreshState,
            enabled=trackerRefreshEnabled,onRefresh=scan)){
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)){
            if(model.loading)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(setup){
                if(model.vaultInvalid)Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface){
                    Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                        Text("Local authorisation unavailable",fontSize=19.sp,fontWeight=FontWeight.SemiBold)
                        Text("Restart your phone and reopen Tag Finder first. If it remains unreadable, check that any trackers are silent, then use Android App info → Storage → Clear data and set them up again.",color=Muted,fontSize=13.sp)
                        Text("Clearing data removes saved trackers, photos, settings, Map data and widget bindings from this phone. It does not reset the trackers or your Tile account.",color=Muted,fontSize=13.sp)
                        Button(openAppSettings,Modifier.fillMaxWidth().height(50.dp),shape=buttonShape){Text("Open app settings")}
                    }
                }
                else if(choices.isEmpty())LoginCard(
                    title=if(model.replacement!=null)"Choose a replacement tracker" else "Connect your trackers",
                    description="Use your Tile email and password, including the Tile account you linked to Life360. Nearby Ring and Stop work offline after setup.",
                    busy=model.authBusy,submit=model::signIn,
                    footer="Unofficial Tile account connection. Your password is sent directly to Tile over HTTPS and isn't saved.")
                else{
                    val replace=model.replacement!=null
                    var selected by remember(choices,replace){mutableStateOf(if(replace)emptySet() else choices.filter{it.canEnroll}.map{it.selectionId}.toSet())}
                    Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface){
                        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                            Text(if(replace)"Choose one tracker" else "Choose your trackers",fontSize=18.sp,fontWeight=FontWeight.SemiBold)
                            Text("Select trackers whose ownership is verified. Shared or unverified devices need the official account controls.",color=Muted,fontSize=13.sp)
                            choices.forEach{choice->
                                val id=choice.selectionId
                                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(enabled=choice.canEnroll){
                                    selected=if(replace)setOf(id) else if(id in selected)selected-id else selected+id
                                },verticalAlignment=Alignment.CenterVertically){
                                    if(replace)RadioButton(id in selected,{selected=setOf(id)},enabled=choice.canEnroll)
                                    else Checkbox(id in selected,{checked->selected=if(checked)selected+id else selected-id},enabled=choice.canEnroll)
                                    Column(Modifier.weight(1f)){
                                        Text(choice.title,fontSize=17.sp,color=if(choice.canEnroll)MaterialTheme.colorScheme.onSurface else Muted)
                                        Text(when(choice.role){
                                            AccountTrackerRole.OWNER->if(choice.canEnroll)"Owner" else "Owner · compatible key unavailable"
                                            AccountTrackerRole.SHARED->"Shared · offline access unavailable"
                                            else->"Ownership not verified"
                                        },color=Muted,fontSize=12.sp)
                                    }
                                }
                            }
                            Button({model.selectCollars(selected){setupOpen=false;mapTab=false;afterSetup()}},
                                Modifier.fillMaxWidth().height(50.dp),enabled=selected.isNotEmpty()&&!model.authBusy,shape=buttonShape){
                                Text(if(replace)"Replace tracker" else "Add selected trackers")
                            }
                            TextButton(model::clearChoices,enabled=!model.authBusy){Text("Cancel",color=Focus)}
                        }
                    }
                }
            }
            if(model.message.isNotBlank()){
                Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=cardShape){
                    Row(Modifier.fillMaxWidth().padding(start=12.dp,top=4.dp,bottom=4.dp),verticalAlignment=Alignment.CenterVertically){
                        Text(model.message,Modifier.weight(1f),fontSize=13.sp)
                        TextButton({model.message=""}){Text("OK",color=Focus)}
                    }
                }
            }
            if(!setup&&!model.loading){
                if(mapTab) MapContent(model,dogs,now,mapSelectedId,{mapSelectedId=it},::openDetails,
                    basemapAllowed=basemapAllowed,clearingTiles=clearingTiles,tileNotice=tileNotice,
                    onRequestBasemapConsent={showTileConsent=true})
                else{
                    if(model.scanning&&!model.refreshing)LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),color=Focus)
                    if(dogs.isEmpty()&&hiddenDogs.isNotEmpty()){
                        Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface){
                            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                                Text("No visible trackers",fontWeight=FontWeight.SemiBold,fontSize=18.sp)
                                Text("Your hidden trackers are still saved on this phone.",color=Muted,fontSize=13.sp)
                                Button({hiddenOpen=true},Modifier.fillMaxWidth()){Text("Restore a tracker")}
                            }
                        }
                    }else TrackerCards(model,dogs,now,grid,compactList,
                        operate=operate,manage={managing=it},details=::openDetails)
                    if(model.message.contains("Bluetooth",ignoreCase=true))
                        TextButton(enableBluetooth){Text("Enable Bluetooth",color=Focus)}
                    else if(!model.nearbyAllowed)
                        TextButton(scan,enabled=model.activeDog==null){Text("Allow Nearby devices",color=Focus)}
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        if(trackerRefreshEnabled) PullToRefreshDefaults.Indicator(
            state=refreshState,isRefreshing=model.refreshing,
            modifier=Modifier.align(Alignment.TopCenter),color=Focus)
        }
        if(!setup&&!model.loading){
            // Floating rounded two-destination bar, inside safe system insets
            // and independent of scroll content. No People/Me/extra tabs.
            Surface(shape=RoundedCornerShape(24.dp),color=MaterialTheme.colorScheme.surface,
                tonalElevation=3.dp,shadowElevation=8.dp,
                modifier=Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=8.dp)){
                Row(Modifier.padding(5.dp).selectableGroup(),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    TabChoice("Trackers",!mapTab,{selectTab(false)},Modifier.weight(1f),mapIcon=false)
                    TabChoice("Map",mapTab,{selectTab(true)},Modifier.weight(1f),mapIcon=true)
                }
            }
        }
    }
    }

    if(appearanceOpen)AlertDialog(
        onDismissRequest={appearanceOpen=false},title={Text("Appearance")},
        text={
            Column(Modifier.fillMaxWidth().heightIn(max=460.dp).verticalScroll(rememberScrollState()).selectableGroup()){
                Text("Theme",fontSize=15.sp,fontWeight=FontWeight.SemiBold)
                Appearance.entries.forEach { option ->
                    Row(Modifier.fillMaxWidth().heightIn(min=48.dp)
                        .selectable(selected=appearance==option,role=Role.RadioButton,onClick={
                            if(!saveAppearance(option))model.message="Couldn't save appearance."
                        }),verticalAlignment=Alignment.CenterVertically){
                        RadioButton(selected=appearance==option,onClick=null)
                        Spacer(Modifier.width(12.dp))
                        Text(option.label,fontSize=16.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("Layout",fontSize=15.sp,fontWeight=FontWeight.SemiBold)
                listOf(false to "List",true to "Grid").forEach { (gridLayout,label) ->
                    Row(Modifier.fillMaxWidth().heightIn(min=48.dp)
                        .selectable(selected=grid==gridLayout,role=Role.RadioButton,onClick={
                            if(layoutPrefs.edit().putBoolean("grid",gridLayout).commit())grid=gridLayout
                            else model.message="Couldn't save layout."
                        }),verticalAlignment=Alignment.CenterVertically){
                        RadioButton(selected=grid==gridLayout,onClick=null)
                        Spacer(Modifier.width(12.dp))
                        Text(label,fontSize=16.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("List density",fontSize=15.sp,fontWeight=FontWeight.SemiBold)
                listOf(false to "Comfortable",true to "Compact").forEach { (compact,label) ->
                    Row(Modifier.fillMaxWidth().heightIn(min=48.dp)
                        .selectable(selected=compactList==compact,role=Role.RadioButton,onClick={
                            if(layoutPrefs.edit().putBoolean("compact-list",compact).commit())compactList=compact
                            else model.message="Couldn't save list density."
                        }),verticalAlignment=Alignment.CenterVertically){
                        RadioButton(selected=compactList==compact,onClick=null)
                        Spacer(Modifier.width(12.dp))
                        Text(label,fontSize=16.sp)
                    }
                }
            }
        },
        confirmButton={TextButton({appearanceOpen=false}){Text("Done",color=Focus)}})
    if(organising)OrganiseSheet(dogs,model.mutationBusy,
        close={organising=false}, save={order->model.reorder(order);organising=false})

    dogs.firstOrNull{it.id==details}?.let{ dog ->
        TrackerDetailSheet(model,dog,now,
            close=::closeDetails,manage={details=null;managing=dog.id},
            openMapTab={details=null;mapSelectedId=dog.id;mapTab=true;refreshIfAllowed(true)},
            command={operate(dog,it)},refreshNearby=scan)
    }

    val current=dogs.firstOrNull{it.id==managing}
    if(current!=null){
        val safe=!current.mayBeRinging&&current.activeAction==null&&model.activeDog==null&&!model.mutationBusy&&!model.sharingBusy
        val ringActive=current.mayBeRinging||current.activeAction==RingAction.RING
        ModalBottomSheet(onDismissRequest={managing=null},containerColor=MaterialTheme.colorScheme.surface){
            Column(Modifier.fillMaxWidth().heightIn(max=520.dp).verticalScroll(rememberScrollState())
                .padding(horizontal=20.dp).padding(bottom=28.dp),
                verticalArrangement=Arrangement.spacedBy(12.dp)){
                Column(verticalArrangement=Arrangement.spacedBy(2.dp)){
                    Text(current.name,fontSize=20.sp,fontWeight=FontWeight.SemiBold)
                    Text(if(current.accountRole==AccountTrackerRole.OWNER)"Ownership verified when added" else "Previously added",
                        color=Muted,fontSize=12.sp)
                    current.battery?.let{battery->
                        Text("Battery: "+batteryLabel(battery)+" · "+(if(battery.source==BatterySource.OWNER_ACCOUNT)"Tile account retrieved " else "BLE read ")+dateTime(battery.observedAt),color=Muted,fontSize=12.sp)
                    }
                }
                // Stop remains at the top whenever a ring is active or unresolved;
                // the main row and detail header otherwise own Ring/Stop.
                val showStop=ringActive&&current.activeAction!=RingAction.STOP
                val showClear=current.mayBeRinging&&current.recoveryUntil?.let{now>it}==true&&current.activeAction==null
                if(showStop||showClear){
                    ManageSection("Ringing"){
                        if(showStop)SheetAction("Stop tracker",enabled=true){managing=null;operate(current,RingAction.STOP)}
                        if(showStop&&showClear)ManageDivider()
                        if(showClear)SheetAction("Clear unresolved ring record",color=CautionTint){managing=null;discard=current}
                    }
                }
                ManageSection("Item"){
                    SheetAction("Rename item",enabled=!model.mutationBusy){managing=null;rename=current}
                    ManageDivider()
                    SheetAction("Change photo",enabled=!model.mutationBusy){managing=null;pickPhoto(current.id)}
                    if(current.photoRevision!=null){
                        ManageDivider()
                        SheetAction("Remove photo",enabled=!model.mutationBusy){managing=null;model.removePhoto(current.id)}
                    }
                }
                val ringtoneCapability=model.ringtoneCapability(current)
                val ringtoneIdle=!current.mayBeRinging&&current.activeAction==null&&model.activeDog==null&&
                    !model.mutationBusy&&!model.ringtoneBusy
                ManageSection("Ringing & alerts"){
                    SheetAction("Tile ringtone",enabled=RingtoneUiPolicy.available(current.accountRole,ringtoneCapability,ringtoneIdle)){
                        managing=null;ringtonePicker=current;model.openTileRingtones(current)
                    }
                    RingtoneUiPolicy.reason(current.accountRole,ringtoneCapability)?.let{ManageNote(it)}
                    ManageDivider()
                    SheetAction("Alerts",enabled=!model.mutationBusy){managing=null;alertPicker=current}
                }
                val sharingAllowed=SharingPolicy.canOpenSharing(current.accountRole)
                val sharingIdle=!model.mutationBusy&&!model.ringtoneBusy&&!model.sharingBusy&&model.activeDog==null
                ManageSection("Sharing & If found"){
                    SheetAction("If found card",enabled=!model.mutationBusy){managing=null;ownerCardId=current.id}
                    ManageDivider()
                    SheetAction("Tile sharing (experimental)",enabled=sharingAllowed&&sharingIdle){
                        managing=null;sharingPicker=current;model.openTileSharing(current)
                    }
                    if(!sharingAllowed)ManageNote("Sharing needs verified ownership.")
                }
                ManageSection("This phone"){
                    if(!safe)ManageNote("Stop the tracker before hiding, replacing or removing it.",top=10.dp,bottom=2.dp)
                    SheetAction("Test Find my phone",enabled=model.nearbyAllowed&&!current.mayBeRinging&&
                        current.activeAction==null&&model.activeDog==null&&!model.mutationBusy){managing=null;reversePicker=current}
                    ManageDivider()
                    SheetAction("Hide on this phone",enabled=safe){managing=null;hidePicker=current}
                    if(current.deviceInfo?.model !in setOf("Tile Slim","Tile Sticker")){
                        ManageDivider()
                        SheetAction("Battery replacement",enabled=safe){managing=null;batteryReplacementPicker=current}
                    }
                    ManageDivider()
                    SheetAction("Replace tracker",enabled=safe){managing=null;model.prepareEnrollment(current);setupOpen=true}
                    ManageDivider()
                    SheetAction("Remove assignment",enabled=safe,color=MaterialTheme.colorScheme.error){managing=null;removal=current}
                }
            }
        }
    }
    if(hiddenOpen){
        ModalBottomSheet(onDismissRequest={hiddenOpen=false},containerColor=MaterialTheme.colorScheme.surface){
            Column(Modifier.fillMaxWidth().heightIn(max=440.dp).verticalScroll(rememberScrollState())
                .padding(horizontal=20.dp).padding(bottom=28.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text("Hidden trackers",fontSize=20.sp,fontWeight=FontWeight.SemiBold)
                Text("Only hidden on this phone. Restore to use them again.",fontSize=13.sp,color=Muted)
                if(hiddenDogs.isEmpty())Text("No hidden trackers.",color=Muted)
                hiddenDogs.forEach{item->
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                        Avatar(model,item,null,44.dp)
                        Text(item.name,Modifier.weight(1f).padding(start=12.dp),fontWeight=FontWeight.Medium)
                        TextButton({model.setHidden(item,false)},
                            modifier=Modifier.semantics{contentDescription="Restore ${item.name}"},
                            enabled=!model.mutationBusy&&model.activeDog==null){Text("Restore",color=Focus)}
                    }
                }
            }
        }
    }
    hidePicker?.let{dog->
        AlertDialog(onDismissRequest={hidePicker=null},title={Text("Hide "+dog.name+"?")},
            text={Text("This hides it on this phone only. Its name, photo and setup stay saved. Nearby checks stop; alerts, saved Map reports and widget link are cleared. If no visible trackers remain, Map sign-in is cleared too. Restore it later from Hidden trackers.")},
            confirmButton={TextButton({hidePicker=null;model.setHidden(dog,true)},enabled=!model.mutationBusy){Text("Hide",color=Focus)}},
            dismissButton={TextButton({hidePicker=null}){Text("Cancel")}})
    }
    batteryReplacementPicker?.let{dog->
        AlertDialog(onDismissRequest={batteryReplacementPicker=null},title={Text("Battery replacement")},
            text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text("If this tracker has a replaceable battery and you fitted a new one today, record it here.")
                Text("This is a note on this phone only. It won't change the last measured battery status or reset battery alerts.",color=Muted,fontSize=13.sp)
                dog.localBatteryReplacedAt?.let{Text("Last recorded: "+dateTime(it),fontSize=13.sp)}
                if(dog.localBatteryReplacedAt!=null)TextButton({batteryReplacementPicker=null;model.recordBatteryReplacement(dog,false)}){Text("Clear local note",color=Muted)}
            }},
            confirmButton={TextButton({batteryReplacementPicker=null;model.recordBatteryReplacement(dog,true)},enabled=!model.mutationBusy){Text("Record today",color=Focus)}},
            dismissButton={TextButton({batteryReplacementPicker=null}){Text("Cancel")}})
    }
    if(connectionSettings)AlertDialog(onDismissRequest={connectionSettings=false},title={Text("Connection mode")},
        text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
            listOf(true to "Fast",false to "Shared-friendly").forEach{(fast,label)->
                Row(Modifier.fillMaxWidth().heightIn(min=44.dp).selectable(model.warmConnections==fast,role=Role.RadioButton,
                    onClick={model.setConnectionMode(fast)}),verticalAlignment=Alignment.CenterVertically){
                    RadioButton(model.warmConnections==fast,onClick=null);Spacer(Modifier.width(12.dp))
                    Column{Text(label,fontWeight=FontWeight.SemiBold)
                        Text(if(fast)"Prepare short nearby connections while the app is open." else "Connect only when you Ring, Stop or explicitly prepare a test.",color=Muted,fontSize=12.sp)}
                }
            }
            Text("Useful if another phone uses the same trackers. Each tracker may allow only one Bluetooth connection at a time.",color=Muted,fontSize=12.sp)
        }},confirmButton={TextButton({connectionSettings=false}){Text("Done",color=Focus)}})

    alertPicker?.let{dog->
        val item=dogs.singleOrNull{it.id==dog.id&&it.assignmentRevision==dog.assignmentRevision}
        val alert=item?.let(model::alertsFor)?:TrackerAlertView()
        AlertDialog(onDismissRequest={alertPicker=null},title={Text("Alerts · ${dog.name}")},
            text={Column(Modifier.heightIn(max=440.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text("Optional alerts for this item. They never ring your tracker automatically.",fontSize=13.sp,color=Muted)
                Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(alert.nearby,{checked->item?.let{alertAction(it,AlertKind.NEARBY,checked)}},enabled=item!=null)
                    Column(Modifier.weight(1f)){Text("Notify when nearby");Text(alert.nearbyStatus.ifBlank{"One alert on a fresh Bluetooth sighting within 24 hours."},color=Muted,fontSize=12.sp)}
                }
                HorizontalDivider()
                Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(alert.separation,{checked->item?.let{alertAction(it,AlertKind.SEPARATION,checked)}},enabled=item!=null)
                    Column(Modifier.weight(1f)){Text("Nearby separation watch");Text(alert.separationStatus.ifBlank{"After a positive sighting, watch for confirmed absence. Active notification, up to 8 hours."},color=Muted,fontSize=12.sp)}
                }
                Text("Bluetooth loss is not proof an item was left behind. Alerts may be delayed or paused by Android; not for safety-critical tracking.",fontSize=12.sp,color=Muted)
                HorizontalDivider()
                Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(alert.report,{checked->item?.let{alertAction(it,AlertKind.REPORT,checked)}},enabled=item!=null&&(model.mapEnabled||alert.report))
                    Column(Modifier.weight(1f)){Text("Notify on new map report");Text("One alert after your next manual Map update returns a newer report. No background polling.",color=Muted,fontSize=12.sp)}
                }
                HorizontalDivider()
                Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(alert.battery,{checked->item?.let{alertAction(it,AlertKind.BATTERY,checked)}},enabled=item!=null)
                    Column(Modifier.weight(1f)){Text("Low battery");Text("One alert after an updated battery reading (such as when you update Map). No background checks.",color=Muted,fontSize=12.sp)}
                }
            }},confirmButton={TextButton({alertPicker=null}){Text("Done",color=Focus)}})
    }

    reversePicker?.let{dog->
        var legacy by remember(dog.id,dog.assignmentRevision){mutableStateOf(false)}
        var action by remember(dog.id,dog.assignmentRevision){mutableStateOf(false)}
        var screenOff by remember(dog.id,dog.assignmentRevision){mutableStateOf(false)}
        val item=dogs.singleOrNull{it.id==dog.id&&it.assignmentRevision==dog.assignmentRevision}
        val active=model.reverseActive||model.phoneFind.active
        val status=if(model.phoneFind.active||model.phoneFind.target==ReadyAssignment(dog.id,dog.assignmentRevision))
            model.phoneFind.status else model.reverseStatus
        AlertDialog(onDismissRequest={model.stopReverseTest();model.stopPhoneFind();reversePicker=null},title={Text("Find my phone")},
            text={Column(Modifier.heightIn(max=440.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text("Use only an earlier tracker without SOS capability; never use an SOS action. This does not change any press-action setting.",color=Muted,fontSize=13.sp)
                Row(Modifier.fillMaxWidth().selectable(legacy,enabled=!active,role=Role.Checkbox,onClick={legacy=!legacy}),verticalAlignment=Alignment.CenterVertically){
                    Checkbox(legacy,onCheckedChange=null,enabled=!active)
                    Text("I confirmed this tracker has no SOS press action and is not a 2024+ SOS model.")
                }
                Row(Modifier.fillMaxWidth().selectable(action,enabled=!active,role=Role.Checkbox,onClick={action=!action}),verticalAlignment=Alignment.CenterVertically){
                    Checkbox(action,onCheckedChange=null,enabled=!active)
                    Text("Double press was already configured to Ring my phone in the official app.")
                }
                Row(Modifier.fillMaxWidth().selectable(screenOff,enabled=!active,role=Role.Checkbox,onClick={screenOff=!screenOff}),verticalAlignment=Alignment.CenterVertically){
                    Checkbox(screenOff,onCheckedChange=null,enabled=!active)
                    Column{Text("Keep listening while the screen is off")
                        Text("Up to 10 minutes with a visible notification and Stop action. Experimental; Android may restrict screen-off listening or audio.",color=Muted,fontSize=12.sp)}
                }
                if(active||status.isNotBlank())Text(status,fontSize=13.sp,color=Muted)
                if(active)Text(if(item?.ready==true)"Connected · ready" else "Waiting for connection",color=Focus,fontWeight=FontWeight.SemiBold)
                Text("A verified double press can play a short phone beep. Silent mode and Do Not Disturb are respected; a second double press, Stop, or timeout ends it.",fontSize=12.sp,color=Muted)
            }},confirmButton={
                if(active)TextButton({model.stopReverseTest();model.stopPhoneFind()}){Text("Stop",color=CautionTint)}
                else TextButton({
                    item?.let{ if(screenOff)model.beginPhoneFind(it,legacy,action) else model.beginReverseTest(it,legacy,action) }
                },enabled=legacy&&action&&item!=null&&model.nearbyAllowed&&model.activeDog==null&&!model.mutationBusy){
                    Text(if(screenOff)"Start screen-off session" else "Start test",color=Focus)
                }
            },dismissButton={TextButton({model.stopReverseTest();model.stopPhoneFind();reversePicker=null}){Text("Close",color=Focus)}})
    }
    ringtonePicker?.let{opened->
        val target=ReadyAssignment(opened.id,opened.assignmentRevision)
        val current=dogs.singleOrNull{it.id==opened.id&&it.assignmentRevision==opened.assignmentRevision}
        val state=model.ringtoneUi.takeIf{it.target==target}
        if(current==null||state==null){
            LaunchedEffect(target){ringtoneConfirm=null;ringtonePicker=null;model.closeTileRingtones()}
        }else{
            val capability=model.ringtoneCapability(current)
            val supported=current.accountRole.canUseOwnerTools&&
                capability!=ProgrammableSoundCapability.NOT_ADVERTISED
            AlertDialog(
                onDismissRequest={if(state.canClose){ringtoneConfirm=null;ringtonePicker=null;model.closeTileRingtones()}},
                properties=DialogProperties(dismissOnBackPress=state.canClose,dismissOnClickOutside=state.canClose),
                title={Text("Tile ringtone")},
                text={Column(Modifier.heightIn(max=460.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement=Arrangement.spacedBy(8.dp)){
                    Text("Official free Tile Tones. This replaces the Tile's saved Find ringtone with an official signed file and writes it to the Tile. It doesn't change your phone's ringtone. If it fails or is interrupted, the old ringtone may remain. Keep the tracker nearby and the app open.",
                        fontSize=13.sp,color=Muted)
                    if(!supported)Text(RingtoneUiPolicy.reason(current.accountRole,capability)
                        ?:"Tile ringtone isn't available for this tracker.",color=CautionTint,fontSize=13.sp)
                    when(state.stage){
                        RingtoneUiStage.LOADING,RingtoneUiStage.DOWNLOADING,RingtoneUiStage.INSTALLING->{
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){
                                CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                                Text(state.status,fontSize=14.sp,fontWeight=FontWeight.Medium)
                            }
                            if(state.stage==RingtoneUiStage.INSTALLING)
                                Text("Keep the app open and the tracker nearby until it finishes. If it fails or is interrupted, the old ringtone may remain.",fontSize=12.sp,color=Muted)
                        }
                        RingtoneUiStage.READY->{
                            if(state.songs.isEmpty()){
                                Text(state.status,fontSize=13.sp,color=Muted)
                            }else{
                                Text("Choose a ringtone for ${current.name}",fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                                Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement=Arrangement.spacedBy(2.dp)){
                                    state.songs.forEach{song->
                                        Row(Modifier.fillMaxWidth().heightIn(min=44.dp)
                                            .selectable(state.selectedId==song.id,enabled=supported,role=Role.RadioButton,
                                                onClick={model.selectTileRingtone(current,song.id)}),
                                            verticalAlignment=Alignment.CenterVertically){
                                            RadioButton(state.selectedId==song.id,onClick=null,enabled=supported)
                                            Spacer(Modifier.width(12.dp))
                                            Text(song.name,modifier=Modifier.weight(1f),fontSize=15.sp)
                                        }
                                    }
                                }
                                if(capability==ProgrammableSoundCapability.UNKNOWN)
                                    Text("Support is checked on the tracker before anything is written.",fontSize=12.sp,color=Muted)
                            }
                        }
                        RingtoneUiStage.SUCCESS->Text(state.status,fontSize=14.sp,fontWeight=FontWeight.Medium,color=SignalTint)
                        RingtoneUiStage.FAILED->Text(state.status,fontSize=14.sp,color=CautionTint)
                        RingtoneUiStage.IDLE->Unit
                    }
                }},
                confirmButton={
                    when(state.stage){
                        RingtoneUiStage.READY->TextButton({
                            val selected=state.selected
                            if(selected!=null)ringtoneConfirm=selected
                        },enabled=state.canInstall&&supported){Text("Continue",color=Focus)}
                        RingtoneUiStage.FAILED->TextButton({
                            ringtoneConfirm=null;model.retryTileRingtoneSelection(current)
                        },enabled=!state.busy){Text(if(state.songs.isNotEmpty())"Choose again" else "Reload",color=Focus)}
                        RingtoneUiStage.SUCCESS->TextButton({
                            ringtoneConfirm=null;ringtonePicker=null;model.closeTileRingtones()
                        }){Text("Close",color=Focus)}
                        RingtoneUiStage.IDLE,RingtoneUiStage.LOADING,RingtoneUiStage.DOWNLOADING,
                        RingtoneUiStage.INSTALLING->Unit
                    }
                },
                dismissButton={
                    if(state.stage==RingtoneUiStage.READY||state.stage==RingtoneUiStage.FAILED)
                        TextButton({ringtoneConfirm=null;ringtonePicker=null;model.closeTileRingtones()}){
                            Text("Close",color=Focus)
                        }
                })
            if(ringtoneConfirm!=null&&state.stage==RingtoneUiStage.READY&&
                state.selected?.id==ringtoneConfirm?.id&&supported){
                val song=ringtoneConfirm!!
                AlertDialog(onDismissRequest={ringtoneConfirm=null},
                    title={Text("Replace saved Find ringtone?")},
                    text={Text("This writes “${song.name}” to ${current.name} as its saved Find ringtone, replacing the current Tile ringtone. It uses the official signed Tile file and doesn't change your phone's ringtone. If it fails or is interrupted, the old ringtone may remain. Keep the tracker nearby and the app open.")},
                    confirmButton={TextButton({
                        ringtoneConfirm=null;model.installTileRingtone(current,song.id)
                    }){Text("Write to Tile",color=Focus)}},
                    dismissButton={TextButton({ringtoneConfirm=null}){Text("Cancel")}})
            }
        }
    }
    sharingPicker?.let{opened->
        val target=ReadyAssignment(opened.id,opened.assignmentRevision)
        val current=dogs.singleOrNull{it.id==opened.id&&it.assignmentRevision==opened.assignmentRevision}
        val state=model.sharingUi.takeIf{it.target==target}
        if(current==null||state==null){
            LaunchedEffect(target){sharingPicker=null;model.closeTileSharing()}
        }else{
            var email by remember(opened.id){mutableStateOf("")}
            var password by remember(opened.id){mutableStateOf("")}
            var recipient by remember(opened.id){mutableStateOf("")}
            var token by remember(opened.id){mutableStateOf("")}
            var confirm by remember { mutableStateOf<SharingConfirmation?>(null) }
            val owner=SharingPolicy.canOpenSharing(current.accountRole)
            val mutations=SharingPolicy.mutationsAvailable()
            val acceptEnabled=SharingPolicy.acceptAvailable()
            val authEntered=email.isNotBlank()&&password.isNotBlank()
            val idle=!state.busy
            val recipientProblem=when{
                recipient.isBlank()->null
                SharingValidation.normaliseEmail(recipient)==null->"Enter a valid email address."
                SharingValidation.sameEmail(recipient,email)->"Use a different email from your Tile account."
                else->null
            }
            AlertDialog(
                onDismissRequest={if(idle){confirm=null;sharingPicker=null;model.closeTileSharing()}},
                properties=DialogProperties(dismissOnBackPress=idle,dismissOnClickOutside=idle),
                title={Text("Tile sharing (experimental)")},
                text={Column(Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement=Arrangement.spacedBy(8.dp)){
                    Text("Tile sharing · ${current.name}",fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                    Text(SharingPolicy.EXPERIMENTAL_NOTE,fontSize=13.sp,color=CautionTint)
                    Text(SharingPolicy.READ_ONLY_NOTE,fontSize=12.sp,color=Muted)
                    if(!mutations)Text(SharingPolicy.UNAVAILABLE_REASON,fontSize=13.sp,color=CautionTint)
                    if(!owner)Text("Sharing needs verified ownership.",fontSize=13.sp,color=CautionTint)
                    Text("Your Tile account email and password are used only for this request and aren't saved. Recipient emails stay in memory on this screen only.",fontSize=12.sp,color=Muted)
                    OutlinedTextField(email,{email=it.take(254)},Modifier.fillMaxWidth(),singleLine=true,
                        label={Text("Tile email")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Email),
                        enabled=owner&&idle)
                    OutlinedTextField(password,{password=it},Modifier.fillMaxWidth(),singleLine=true,
                        label={Text("Tile password")},visualTransformation=PasswordVisualTransformation(),
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password),
                        enabled=owner&&idle)
                    Button({val enteredEmail=email;val enteredPassword=password;password=""
                        model.refreshTileSharing(current,enteredEmail,enteredPassword)},
                        Modifier.fillMaxWidth(),enabled=owner&&idle&&authEntered,shape=buttonShape){
                        Text("Load sharing (read-only)")
                    }
                    if(state.busy)Row(verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(10.dp)){
                        CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                        Text(state.status,fontSize=13.sp,fontWeight=FontWeight.Medium)
                    }else if(state.status.isNotBlank()){
                        Text(state.status,fontSize=13.sp,
                            color=if(state.stage==SharingUiStage.FAILED)CautionTint else Muted)
                    }
                    if(state.relationships.isNotEmpty()){
                        Text("Current sharing",fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                        state.relationships.forEach{row->
                            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                                Column(Modifier.weight(1f)){
                                    Text(row.email?:"Recipient email not returned by Tile",fontSize=14.sp)
                                    Text(listOfNotNull(
                                        if(row.direction==SharingDirection.OUTGOING)"Outgoing" else "Incoming",
                                        when(row.mode){"GRANTER"->"Shared";"INVITER"->"Invite pending";"GRANTEE"->"Shared with you";else->"Invite"},
                                        if(row.email==null)"Cannot remove without recipient email" else null
                                    ).joinToString(" · "),fontSize=12.sp,color=Muted)
                                }
                                if(row.direction==SharingDirection.OUTGOING&&row.email!=null)
                                    TextButton({confirm=SharingConfirmation.Unshare(row.email)},
                                        enabled=mutations&&idle&&authEntered){Text("Remove (experimental)",color=CautionTint)}
                            }
                        }
                    }
                    Text("Experimental invite by email",fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                    OutlinedTextField(recipient,{recipient=it.take(254)},Modifier.fillMaxWidth(),singleLine=true,
                        label={Text("Recipient email")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Email),
                        enabled=owner&&mutations&&idle)
                    recipientProblem?.let{Text(it,fontSize=12.sp,color=CautionTint)}
                    Button({val normalised=SharingValidation.normaliseEmail(recipient)
                        if(normalised!=null)confirm=SharingConfirmation.Invite(normalised)},
                        Modifier.fillMaxWidth(),
                        enabled=owner&&mutations&&idle&&authEntered&&recipient.isNotBlank()&&recipientProblem==null,
                        shape=buttonShape){Text("Experimental invite by email")}
                    if(mutations)Text("Experimental: one foreground request per confirmation, with no automatic retry. Verify changes in the official Tile/Life360 app.",
                        fontSize=12.sp,color=Muted)
                    else Text("Invite and remove are disabled in this build.",
                        fontSize=12.sp,color=Muted)
                    Text("Accept a share link (disabled)",fontSize=14.sp,fontWeight=FontWeight.SemiBold)
                    OutlinedTextField(token,{token=it.take(2048)},Modifier.fillMaxWidth(),singleLine=true,
                        label={Text("Share token")},enabled=acceptEnabled&&idle)
                    Button({confirm=SharingConfirmation.Accept(token)},Modifier.fillMaxWidth(),
                        enabled=acceptEnabled&&idle&&authEntered&&SharingValidation.normaliseToken(token)!=null,
                        shape=buttonShape){Text("Accept share link (disabled)")}
                    if(!acceptEnabled)Text(SharingPolicy.ACCEPT_UNAVAILABLE_REASON,
                        fontSize=12.sp,color=CautionTint)
                }},
                confirmButton={TextButton({confirm=null;sharingPicker=null;model.closeTileSharing()},
                    enabled=idle){Text("Close",color=Focus)}},
                dismissButton={})
            confirm?.let{action->
                when(action){
                    is SharingConfirmation.Invite->AlertDialog(
                        onDismissRequest={confirm=null},
                        title={Text("Share this tracker?")},
                        text={Text(SharingMessages.inviteConfirmation(current.name,action.recipient))},
                        confirmButton={TextButton({confirm=null
                            model.inviteTileShare(current,email,password,action.recipient,true);password="";recipient=""}){
                            Text("Share",color=Focus)}},
                        dismissButton={TextButton({confirm=null}){Text("Cancel",color=Focus)}})
                    is SharingConfirmation.Unshare->AlertDialog(
                        onDismissRequest={confirm=null},
                        title={Text("Remove this share?")},
                        text={Text(SharingMessages.unshareConfirmation(current.name,action.recipient))},
                        confirmButton={TextButton({confirm=null
                            model.unshareTileShare(current,email,password,action.recipient,true);password=""}){
                            Text("Remove share",color=CautionTint)}},
                        dismissButton={TextButton({confirm=null}){Text("Cancel",color=Focus)}})
                    is SharingConfirmation.Accept->AlertDialog(
                        onDismissRequest={confirm=null},
                        title={Text("Accept share link?")},
                        text={Text(SharingMessages.acceptConfirmation())},
                        confirmButton={TextButton({confirm=null
                            model.acceptTileShare(email,password,action.token,true);password="";token=""}){
                            Text("Accept",color=Focus)}},
                        dismissButton={TextButton({confirm=null}){Text("Cancel",color=Focus)}})
                }
            }
        }
    }
    rename?.let{dog->
        var name by remember(dog.id){mutableStateOf(dog.name)}
        AlertDialog(onDismissRequest={rename=null},title={Text("Item name")},
            text={OutlinedTextField(name,{name=it.take(100)},singleLine=true,label={Text("Name")})},
            confirmButton={TextButton({model.rename(dog.id,name);rename=null},enabled=name.isNotBlank()){Text("Save",color=Focus)}},
            dismissButton={TextButton({rename=null}){Text("Cancel",color=Focus)}})
    }
    dogs.firstOrNull{it.id==ownerCardId}?.let{dog->
        OwnerCardDialog(model,dog,close={ownerCardId=null},share=shareOwnerCard)
    }
    removal?.let{dog->AlertDialog(onDismissRequest={removal=null},title={Text("Remove ${dog.name}?")},
        text={Text("Removes this local tracking assignment and photo. It does not deactivate, reset or remove your tracker from the Tile account.")},
        confirmButton={TextButton({model.remove(dog);removal=null}){Text("Remove",color=MaterialTheme.colorScheme.error)}},
        dismissButton={TextButton({removal=null}){Text("Cancel",color=Focus)}})}
    discard?.let{dog->AlertDialog(onDismissRequest={discard=null},title={Text("Clear unresolved ring?")},
        text={Text("The app could not confirm the tracker stopped. Clear this local record only if you checked it is silent, or the tracker is lost or being replaced. This does not send Stop.")},
        confirmButton={TextButton({model.discardExpired(dog);discard=null}){Text("Clear record",color=CautionTint)}},
        dismissButton={TextButton({discard=null}){Text("Cancel",color=Focus)}})}
    if(diagnostics){
        LaunchedEffect(Unit){while(true){model.refreshLiveDiagnosticLogging();kotlinx.coroutines.delay(1000L)}}
        AlertDialog(onDismissRequest={diagnostics=false},title={Text("Diagnostics")},
            text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
                Text("Local, redacted connection attempts and app state. No account, tracker ID, key, address or location.")
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                    Column(Modifier.weight(1f)){
                        Text("Live diagnostic logging",fontWeight=FontWeight.SemiBold)
                        Text("Temporary Android debugging log. Turns off after 15 minutes or app restart.",fontSize=12.sp,color=Muted)
                    }
                    Switch(checked=model.liveDiagnosticLogging,onCheckedChange=model::setLiveDiagnosticLogging,
                        modifier=Modifier.semantics{contentDescription="Live diagnostic logging"})
                }
            }},
            confirmButton={TextButton({diagnostics=false;model.exportDiagnostics(shareDiagnostics)}){Text("Share log",color=Focus)}},
            dismissButton={TextButton({diagnostics=false;model.exportDiagnostics(copyDiagnostics)}){Text("Copy log",color=Focus)}})
    }
    if(settings){
        var volume by remember{mutableStateOf(model.ringConfig.volume)}
        var seconds by remember{mutableIntStateOf(model.ringConfig.durationSeconds)}
        AlertDialog(onDismissRequest={settings=false},title={Text("Ring settings")},text={
            Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
                Text("Find tone volume")
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    RingVolume.entries.forEach{v->FilterChip(v==volume,{volume=v},{Text(v.name.lowercase().replaceFirstChar{it.uppercase()})})}
                }
                Text("Find auto-stop attempt: ${seconds}s")
                Slider(seconds.toFloat(),{seconds=it.toInt()},valueRange=3f..30f,steps=26)
                Text("Supported trackers receive a timed-ring request. If the link is lost, the app tries a bounded Stop reconnect. A disconnected tracker may continue sounding.",color=Muted,fontSize=12.sp)
            }
        },confirmButton={TextButton({model.settings(RingSettings(volume,seconds));settings=false}){Text("Save",color=Focus)}},
            dismissButton={TextButton({settings=false}){Text("Cancel",color=Focus)}})
    }
    if(about)AlertDialog(onDismissRequest={about=false},title={Text("Tag Finder · ${BuildConfig.VERSION_NAME}")},
        text={Column(verticalArrangement=Arrangement.spacedBy(9.dp)){
            Text("Independent app for trackers you own or have permission to manage. Not affiliated with Tile or Life360.")
            Text("Nearby controls use locally encrypted authorisations. Sign-in and optional reports use an unofficial Tile account connection. Photos stay private on this phone.")
            Text("No ads or analytics. The app does not upload phone location. Optional map imagery shares the viewed area and IP with OpenFreeMap; launch update checks contact GitHub; installation requires your approval.")
            Text("Map reports are last-reported positions, not live GPS. Opening Maps explicitly shares that point with your chosen maps app.")
            Text("Provided as-is, without guaranteed availability or accuracy. Test physical Ring and Stop; not an emergency or safety-critical device. Your statutory rights remain unaffected.")
            TextButton({about=false;openUpdates()}){Text("App updates",color=Focus)}
        }},confirmButton={TextButton({about=false;license=true}){Text("Licences",color=Focus)}},
        dismissButton={TextButton({about=false}){Text("Close",color=Focus)}})
    if(license)AlertDialog(onDismissRequest={license=false},title={Text("Third-party licences")},
        text={Text(remember{model.licenses()},Modifier.heightIn(max=420.dp).verticalScroll(rememberScrollState()),fontSize=12.sp)},
        confirmButton={TextButton({license=false}){Text("Close",color=Focus)}})
    if(showTileConsent)AlertDialog(
        onDismissRequest={showTileConsent=false},
        title={Text("Enable the basemap?")},
        text={Text("OpenFreeMap provides map imagery. It receives the viewed map tile area and internet address, not your item names, photos or Tile account. Basemap requests occur only while this map is visible. You can disable the basemap at any time.")},
        confirmButton={TextButton({
            showTileConsent=false
            if(EmbeddedBasemapPolicy.setConsent(screenContext,true)){basemapAllowed=true;tileNotice=""}
            else tileNotice="Couldn't save basemap permission."
        }){Text("Enable",color=Focus)}},
        dismissButton={TextButton({showTileConsent=false}){Text("Cancel",color=Focus)}}
    )
    if(mapSignIn)AlertDialog(onDismissRequest=model::cancelMapSignIn,title={Text("Connect Tile Network")},
        properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
        text={
            LoginFields(model.mapBusy,{email,password->model.refreshMap(email,password)},
                description="Use your Tile email and password, including the Tile account you linked to Life360.",
                extra={
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Checkbox(model.rememberMap,model::setRememberMap)
                        Column {
                            Text("Keep me signed in",fontSize=13.sp)
                            Text("Until Tile requires sign-in again.",color=Muted,fontSize=11.sp)
                        }
                    }
                })
        },confirmButton={},dismissButton={TextButton(model::cancelMapSignIn){Text("Cancel",color=Focus)}})
}

@Composable private fun TabChoice(label:String,active:Boolean,onClick:()->Unit,modifier:Modifier,mapIcon:Boolean){
    val tint=if(active)Focus else Muted
    Row(modifier.height(54.dp).clip(RoundedCornerShape(19.dp))
        .background(if(active)SelectedTab else Color.Transparent)
        .selectable(selected=active,role=Role.Tab,onClick=onClick),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
        Canvas(Modifier.size(21.dp)) {
            val w=size.width;val h=size.height
            val stroke=Stroke(width=1.85.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round)
            if(mapIcon){
                val folded=Path().apply{
                    moveTo(w*.08f,h*.25f);lineTo(w*.35f,h*.13f);lineTo(w*.65f,h*.27f)
                    lineTo(w*.92f,h*.15f);lineTo(w*.92f,h*.76f);lineTo(w*.65f,h*.88f)
                    lineTo(w*.35f,h*.74f);lineTo(w*.08f,h*.86f);close()
                }
                drawPath(folded,tint,style=stroke)
                drawLine(tint,Offset(w*.35f,h*.13f),Offset(w*.35f,h*.74f),stroke.width,StrokeCap.Round)
                drawLine(tint,Offset(w*.65f,h*.27f),Offset(w*.65f,h*.88f),stroke.width,StrokeCap.Round)
            }else{
                val tag=Path().apply{
                    moveTo(w*.12f,h*.13f);lineTo(w*.52f,h*.13f);lineTo(w*.93f,h*.54f)
                    quadraticTo(w*.97f,h*.58f,w*.92f,h*.63f);lineTo(w*.63f,h*.92f)
                    quadraticTo(w*.58f,h*.97f,w*.54f,h*.92f);lineTo(w*.12f,h*.51f);close()
                }
                drawPath(tag,tint,style=stroke)
                drawCircle(tint,w*.075f,Offset(w*.31f,h*.31f))
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(label,color=if(active)SelectedTabText else Muted,fontSize=14.sp,fontWeight=if(active)FontWeight.SemiBold else FontWeight.Normal)
    }
}

/** Preview reorders locally by stable ID; saving is one encrypted vault
 * transaction. Drag starts exclusively on a long-pressed handle, never Ring. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun OrganiseSheet(dogs:List<DogDisplay>,busy:Boolean,close:()->Unit,save:(List<String>)->Unit){
    val initial=dogs.map{it.id}
    val byId=dogs.associateBy{it.id}
    var order by remember(initial){mutableStateOf(initial)}
    var dragId by remember{mutableStateOf<String?>(null)}
    var dragBase by remember{mutableStateOf<List<String>>(emptyList())}
    var dragTotal by remember{mutableFloatStateOf(0f)}
    val density=LocalDensity.current
    val step=with(density){70.dp.toPx()}
    val haptic=LocalHapticFeedback.current
    fun finish(){
        if(dragId!=null)return
        if(order==initial)close() else save(order.toList())
    }
    fun move(id:String,direction:Int){
        val from=order.indexOf(id)
        val target=from+direction
        if(from>=0&&target in order.indices&&!busy&&dragId==null)
            order=order.toMutableList().apply{add(target,removeAt(from))}
    }
    ModalBottomSheet(onDismissRequest={if(!busy)finish()},containerColor=MaterialTheme.colorScheme.surface){
        Column(Modifier.fillMaxWidth().padding(horizontal=20.dp).padding(bottom=24.dp),
            verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text("Organise trackers",fontSize=20.sp,fontWeight=FontWeight.SemiBold)
            Text("Hold and drag a handle to rearrange, or use the arrows. Tap Done to save both layouts.",color=Muted,fontSize=13.sp)
            Column(Modifier.fillMaxWidth().heightIn(max=420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(6.dp)){
                order.forEachIndexed { index,id ->
                    val dog=byId[id] ?: return@forEachIndexed
                    key(id){
                        val dragging=dragId==id
                        val offset=if(dragging)dragTotal-(index-dragBase.indexOf(id))*step else 0f
                        Surface(shape=cardShape,color=if(dragging)SelectedTab else MaterialTheme.colorScheme.surfaceVariant,
                            modifier=Modifier.fillMaxWidth().height(64.dp).zIndex(if(dragging)1f else 0f)
                                .graphicsLayer{translationY=offset.coerceIn(-step,step)}){
                            Row(Modifier.fillMaxSize().padding(horizontal=4.dp),
                                verticalAlignment=Alignment.CenterVertically){
                                val handleTint=if(dragging)Focus else Muted
                                Box(Modifier.size(48.dp).semantics{contentDescription="Hold and drag ${dog.name}"}
                                    .pointerInput(id,busy){
                                        if(!busy)detectDragGesturesAfterLongPress(
                                            onDragStart={
                                                dragId=id;dragBase=order.toList();dragTotal=0f
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            },
                                            onDragCancel={if(dragId==id){order=dragBase;dragId=null;dragTotal=0f}},
                                            onDragEnd={if(dragId==id){dragId=null;dragTotal=0f}},
                                            onDrag={change,amount->
                                                change.consume()
                                                if(dragId==id){
                                                    dragTotal+=amount.y
                                                    val origin=dragBase.indexOf(id)
                                                    if(origin>=0){
                                                        val target=(origin+(dragTotal/step).roundToInt()).coerceIn(dragBase.indices)
                                                        if(order.indexOf(id)!=target){
                                                            order=dragBase.toMutableList().apply{add(target,removeAt(origin))}
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        }
                                                    }
                                                }
                                            })
                                    },contentAlignment=Alignment.Center){
                                    Canvas(Modifier.size(20.dp)){
                                        for(x in 0..1)for(y in 0..2)
                                            drawCircle(handleTint,1.7.dp.toPx(),Offset(size.width*(.33f+.34f*x),size.height*(.22f+.28f*y)))
                                    }
                                }
                                Text(dog.name,modifier=Modifier.weight(1f).padding(end=4.dp),
                                    fontSize=16.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                                IconButton({move(id,-1)},enabled=index>0&&!busy&&dragId==null,
                                    modifier=Modifier.semantics{contentDescription="Move ${dog.name} up"}){
                                    MoveArrow(true,index>0&&!busy&&dragId==null)
                                }
                                IconButton({move(id,1)},enabled=index<order.lastIndex&&!busy&&dragId==null,
                                    modifier=Modifier.semantics{contentDescription="Move ${dog.name} down"}){
                                    MoveArrow(false,index<order.lastIndex&&!busy&&dragId==null)
                                }
                            }
                        }
                    }
                }
            }
            Button({finish()},Modifier.fillMaxWidth().height(49.dp),enabled=!busy&&dragId==null,shape=buttonShape){Text("Done")}
        }
    }
}

@Composable private fun MoreIcon(){
    val tint=Muted
    Canvas(Modifier.size(22.dp)){for(i in 0..2)drawCircle(tint,1.8.dp.toPx(),Offset(size.width/2,size.height*(.25f+i*.25f)))}
}
@Composable private fun SettingsIcon(tint:Color){
    Canvas(Modifier.size(23.dp)){
        val cx=size.width/2;val cy=size.height/2
        val teeth=8
        val outer=size.minDimension*.47f
        val root=size.minDimension*.35f
        val hole=size.minDimension*.14f
        val step=Math.PI*2.0/teeth
        val gear=Path().apply{
            fillType=PathFillType.EvenOdd
            for(i in 0 until teeth){
                val base=i*step
                val points=floatArrayOf(-.24f,-.13f,.13f,.24f)
                val radii=floatArrayOf(root,outer,outer,root)
                for(j in points.indices){
                    val angle=base+points[j]
                    val x=cx+(cos(angle)*radii[j]).toFloat()
                    val y=cy+(sin(angle)*radii[j]).toFloat()
                    if(i==0&&j==0)moveTo(x,y)else lineTo(x,y)
                }
            }
            close()
            addOval(Rect(cx-hole,cy-hole,cx+hole,cy+hole))
        }
        drawPath(gear,tint)
    }
}
@Composable private fun ManageSection(title:String,content:@Composable ColumnScope.()->Unit){
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)){
        Text(title,color=Muted,fontSize=12.sp,fontWeight=FontWeight.SemiBold,
            modifier=Modifier.padding(start=4.dp))
        Surface(Modifier.fillMaxWidth(),shape=managePanelShape,color=MaterialTheme.colorScheme.surfaceVariant){
            Column(Modifier.fillMaxWidth().padding(vertical=2.dp),content=content)
        }
    }
}
@Composable private fun ManageDivider(){
    HorizontalDivider(Modifier.padding(horizontal=14.dp),color=MaterialTheme.colorScheme.outline)
}
@Composable private fun ManageNote(text:String,color:Color=Muted,top:Dp=0.dp,bottom:Dp=10.dp){
    Text(text,color=color,fontSize=12.sp,
        modifier=Modifier.fillMaxWidth().padding(start=14.dp,end=14.dp,top=top,bottom=bottom))
}
@Composable private fun SheetAction(label:String,enabled:Boolean=true,color:Color=MaterialTheme.colorScheme.onSurface,onClick:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .padding(horizontal=14.dp),verticalAlignment=Alignment.CenterVertically){
        Text(label,color=if(enabled)color else Muted.copy(alpha=.45f),fontSize=16.sp)
    }
}

@Composable private fun LoginCard(title:String,description:String,busy:Boolean,submit:(String,String)->Unit,footer:String){
    Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface){
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
            Text(title,fontSize=19.sp,fontWeight=FontWeight.SemiBold)
            LoginFields(busy,submit,description)
            Text(footer,color=Muted,fontSize=12.sp)
        }
    }
}
@Composable internal fun LoginFields(busy:Boolean,submit:(String,String)->Unit,description:String,extra:@Composable ()->Unit={}){
    // Deliberately NOT rememberSaveable: no credentials in Bundle/process state.
    var email by remember{mutableStateOf("")}
    var password by remember{mutableStateOf("")}
    Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
        Text(description,color=Muted,fontSize=13.sp)
        OutlinedTextField(email,{email=it},Modifier.fillMaxWidth(),label={Text("Tile email")},
            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Email),singleLine=true,enabled=!busy)
        OutlinedTextField(password,{password=it},Modifier.fillMaxWidth(),label={Text("Tile password")},
            visualTransformation=PasswordVisualTransformation(),keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password),
            singleLine=true,enabled=!busy)
        extra()
        Button({
            val e=email;val p=password;email="";password="";submit(e,p)
        },Modifier.fillMaxWidth().height(50.dp),enabled=!busy&&email.isNotBlank()&&password.isNotBlank(),shape=buttonShape){
            if(busy)CircularProgressIndicator(Modifier.size(18.dp),color=Color.White,strokeWidth=2.dp) else Text("Sign in")
        }
    }
}
@Composable internal fun Avatar(model:DogsModel,dog:DogDisplay,onClick:(()->Unit)?,size:Dp=54.dp,rounded:Boolean=false){
    val bitmap by produceState<android.graphics.Bitmap?>(null,dog.id,dog.photoRevision){
        value=if(dog.photoRevision==null)null else model.loadPhoto(dog.id)
    }
    val shape=if(rounded)RoundedCornerShape(16.dp)else CircleShape
    Box(Modifier.size(size).clip(shape).background(AvatarTint)
        .then(if(onClick!=null)Modifier.clickable(role=Role.Button,onClick=onClick)
            .semantics{contentDescription="View ${dog.name} details"}else Modifier),contentAlignment=Alignment.Center){
        if(bitmap!=null)Image(bitmap!!.asImageBitmap(),contentDescription=null,modifier=Modifier.fillMaxSize(),contentScale=ContentScale.Crop)
        else Text(dog.name.take(1).uppercase(),fontSize=22.sp,fontWeight=FontWeight.SemiBold,color=Focus)
    }
}
/** Main list/grid drag uses one stable parent gesture, so moving between
 * columns cannot destroy the pointer handler. Preview lifts the source and
 * highlights a destination; commit one stable-ID permutation on drop. */
@Composable private fun TrackerCards(
    model:DogsModel,dogs:List<DogDisplay>,now:Long,grid:Boolean,compact:Boolean,
    operate:(DogDisplay,RingAction)->Unit,manage:(String)->Unit,details:(String)->Unit
){
    val ids=dogs.map{it.id}
    val haptic=LocalHapticFeedback.current
    val latestIds by rememberUpdatedState(ids)
    val latestBusy by rememberUpdatedState(model.mutationBusy)
    val cardBounds=remember{mutableStateMapOf<String,Rect>()}
    val buttonBounds=remember{mutableStateMapOf<String,Rect>()}
    var origin by remember{mutableStateOf(Offset.Zero)}
    var dragging by remember{mutableStateOf<String?>(null)}
    var destination by remember{mutableStateOf<String?>(null)}
    var finger by remember{mutableStateOf(Offset.Zero)}
    var delta by remember{mutableStateOf(Offset.Zero)}
    val dropTint=Focus
    fun record(id:String,rect:Rect){if(dragging==null)cardBounds[id]=rect}
    fun protected(id:String,action:String)=Modifier.onGloballyPositioned{
        if(dragging==null){
            val p=it.positionInRoot()
            buttonBounds["$id:$action"]=Rect(p,Size(it.size.width.toFloat(),it.size.height.toFloat()))
        }
    }
    fun cancel(){dragging=null;destination=null;delta=Offset.Zero}
    fun drop(){
        val from=dragging
        val to=destination
        val order=latestIds
        cancel()
        if(from!=null&&to!=null&&from!=to&&!latestBusy){
            val moved=TrackerDragOrder.move(order,from,to)
            if(moved!=order)model.reorder(moved)
        }
    }
    Column(Modifier.fillMaxWidth().onGloballyPositioned{origin=it.positionInRoot()}
        .pointerInput(ids,grid,compact){
            detectDragGesturesAfterLongPress(
                onDragStart={point->
                    val rootPoint=point+origin
                    if(!latestBusy&&latestIds.size>1){
                        val hit=latestIds.firstOrNull{cardBounds[it]?.contains(rootPoint)==true}
                        if(hit!=null&&listOf("ring","manage").none{buttonBounds["$hit:$it"]?.contains(rootPoint)==true}){
                            dragging=hit;destination=hit;finger=rootPoint;delta=Offset.Zero
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                    }
                },
                onDragCancel={cancel()},onDragEnd={drop()},
                onDrag={change,amount->
                    if(dragging!=null){
                        change.consume()
                        finger+=amount;delta+=amount
                        val next=latestIds.firstOrNull{cardBounds[it]?.contains(finger)==true}
                        if(next!=null&&destination!=next){
                            destination=next
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                })
        },verticalArrangement=Arrangement.spacedBy(12.dp)){
        val card:@Composable (DogDisplay,Modifier)->Unit={dog,base->
            val lifted=dragging==dog.id
            val target=dragging!=null&&!lifted&&destination==dog.id
            val itemModifier=base.onGloballyPositioned{
                val p=it.positionInRoot()
                record(dog.id,Rect(p,Size(it.size.width.toFloat(),it.size.height.toFloat())))
            }.zIndex(if(lifted)2f else 0f)
                .graphicsLayer{if(lifted){translationX=delta.x;translationY=delta.y;alpha=.91f}}
                .then(if(lifted)Modifier.shadow(12.dp,cardShape) else Modifier)
                .then(if(target)Modifier.border(2.dp,dropTint,cardShape) else Modifier)
                .clip(cardShape).clickable(role=Role.Button){if(dragging==null)details(dog.id)}
                .semantics{contentDescription="View ${dog.name} details"}
            if(grid)DogGridCard(model,dog,now,model.activeDog,itemModifier,
                command={operate(dog,it)},manage={manage(dog.id)},details={details(dog.id)},
                ringBounds=protected(dog.id,"ring"),manageBounds=protected(dog.id,"manage"))
            else DogCard(model,dog,now,model.activeDog,compact,
                command={operate(dog,it)},manage={manage(dog.id)},details={details(dog.id)},modifier=itemModifier,
                ringBounds=protected(dog.id,"ring"),manageBounds=protected(dog.id,"manage"))
        }
        if(grid)dogs.chunked(2).forEach{row->
            Row(Modifier.fillMaxWidth().zIndex(if(row.any{it.id==dragging})2f else 0f),horizontalArrangement=Arrangement.spacedBy(10.dp)){
                row.forEach{dog->key(dog.id){card(dog,Modifier.weight(1f))}}
                if(row.size==1)Spacer(Modifier.weight(1f))
            }
        }else dogs.forEach{dog->key(dog.id){card(dog,Modifier.fillMaxWidth())}}
    }
}
@Composable private fun DogCard(model:DogsModel,dog:DogDisplay,now:Long,globalActive:String?,compact:Boolean,command:(RingAction)->Unit,manage:()->Unit,details:()->Unit,modifier:Modifier=Modifier.fillMaxWidth(),ringBounds:Modifier=Modifier,manageBounds:Modifier=Modifier){
    val active=dog.activeAction!=null
    val stop=dog.mayBeRinging||dog.activeAction==RingAction.RING
    val presence=trackerPresence(dog,now)
    val status=presence.label
    Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface,modifier=modifier){
        if(!compact){
            val meta=trackerCardMeta(dog,now,status)
            Row(Modifier.fillMaxWidth().heightIn(min=88.dp).padding(start=12.dp,end=4.dp,top=8.dp,bottom=8.dp),
                verticalAlignment=Alignment.CenterVertically){
                Avatar(model,dog,null,54.dp,rounded=true)
                Column(Modifier.weight(1f).padding(start=12.dp,end=6.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(6.dp)){
                        Text(dog.name,Modifier.weight(1f,fill=false),fontSize=18.sp,fontWeight=FontWeight.SemiBold,
                            maxLines=1,overflow=TextOverflow.Ellipsis)
                        SignalBars(presence,width=26.dp,height=18.dp,modifier=Modifier.offset(y=(-2).dp))
                    }
                    Text(status,fontSize=13.sp,maxLines=1,overflow=TextOverflow.Ellipsis,
                        color=if(presence.warning)CautionTint else if(presence.ready)SignalTint else Muted)
                    meta?.let{
                        val line=buildAnnotatedString{
                            it.lastSeen?.let{seen->append(seen)}
                            if(it.lastSeen!=null&&it.battery!=null)append(" · ")
                            it.battery?.let{battery->withStyle(SpanStyle(color=CautionTint)){append(battery)}}
                        }
                        Text(line,fontSize=12.sp,color=Muted,maxLines=1,overflow=TextOverflow.Ellipsis)
                    }
                }
                Button({command(if(stop)RingAction.STOP else RingAction.RING)},
                    ringBounds.widthIn(min=68.dp).heightIn(min=48.dp).semantics{
                        contentDescription=if(stop)"Stop ringing ${dog.name}" else "Ring ${dog.name}"
                    },shape=buttonShape,contentPadding=PaddingValues(horizontal=10.dp,vertical=8.dp),
                    enabled=dog.activeAction!=RingAction.STOP&&(stop||globalActive==null),
                    colors=if(stop)ButtonDefaults.buttonColors(containerColor=StopButtonTint,contentColor=Color.White)
                        else ButtonDefaults.buttonColors(containerColor=SelectedTab,contentColor=SelectedTabText)){
                    Text(if(stop||dog.activeAction==RingAction.STOP)"Stop" else "Ring",fontWeight=FontWeight.SemiBold,fontSize=15.sp)
                }
                IconButton(manage,modifier=manageBounds.size(48.dp).semantics{contentDescription="Manage ${dog.name}"}){MoreIcon()}
            }
        }else Row(Modifier.fillMaxWidth().heightIn(min=76.dp).padding(start=12.dp,end=4.dp,top=10.dp,bottom=10.dp),
            verticalAlignment=Alignment.CenterVertically){
            Avatar(model,dog,null,48.dp,rounded=true)
            Column(Modifier.weight(1f).padding(start=10.dp,end=6.dp),
                verticalArrangement=Arrangement.spacedBy(3.dp)){
                Text(dog.name,fontSize=16.sp,fontWeight=FontWeight.SemiBold)
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)){
                    SignalBars(presence,width=27.dp,height=18.dp)
                    Text(status,Modifier.weight(1f),fontSize=12.sp,
                        color=if(presence.warning)CautionTint else if(presence.ready)SignalTint else Muted)
                }
                dog.battery?.takeIf{it.status==BatteryStatus.LOW||it.status==BatteryStatus.DEAD||(it.percent?:100)<=20}?.let{
                    Text("Battery "+batteryLabel(it),color=CautionTint,fontSize=12.sp)
                }
            }
            Button({command(if(stop)RingAction.STOP else RingAction.RING)},
                ringBounds.widthIn(min=64.dp).heightIn(min=48.dp).semantics{
                    contentDescription=if(stop)"Stop ringing ${dog.name}" else "Ring ${dog.name}"
                },
                shape=buttonShape,contentPadding=PaddingValues(horizontal=9.dp,vertical=8.dp),
                enabled=dog.activeAction!=RingAction.STOP&&(stop||globalActive==null),
                colors=if(stop)ButtonDefaults.buttonColors(containerColor=StopButtonTint,contentColor=Color.White) else ButtonDefaults.buttonColors()){
                // The status column already describes connecting/stopping.
                // Keep this action label stable and readable at narrow widths.
                Text(if(stop||dog.activeAction==RingAction.STOP)"Stop" else "Ring",fontWeight=FontWeight.SemiBold,fontSize=14.sp)
            }
            IconButton(manage,modifier=manageBounds.size(48.dp).semantics{contentDescription="Manage ${dog.name}"}){MoreIcon()}
        }
    }
}
@Composable private fun LayoutIcon(isGrid:Boolean){
    val tint=Focus
    Canvas(Modifier.size(22.dp)){
        val w=size.width;val h=size.height
        if(isGrid){
            for(i in 0..2){
                val y=(.22f+.28f*i)*h
                drawLine(tint,Offset(.12f*w,y),Offset(.88f*w,y),2.dp.toPx())
            }
        }else for(x in 0..1)for(y in 0..1){
            drawRoundRect(tint,Offset(w*(.1f+x*.45f),h*(.1f+y*.45f)),Size(w*.35f,h*.35f),CornerRadius(1.5.dp.toPx()))
        }
    }
}
@Composable private fun MoveArrow(up:Boolean,enabled:Boolean){
    val tint=if(enabled)Focus else SubtleTint
    Canvas(Modifier.size(20.dp)){
        val x=size.width/2;val y=size.height/2
        val pointY=if(up)y*.5f else y*1.5f
        val edgeY=if(up)y*1.25f else y*.75f
        drawLine(tint,Offset(size.width*.2f,edgeY),Offset(x,pointY),2.dp.toPx())
        drawLine(tint,Offset(x,pointY),Offset(size.width*.8f,edgeY),2.dp.toPx())
    }
}

@Composable private fun DogGridCard(model:DogsModel,dog:DogDisplay,now:Long,globalActive:String?,
    modifier:Modifier,command:(RingAction)->Unit,manage:()->Unit,details:()->Unit,ringBounds:Modifier=Modifier,manageBounds:Modifier=Modifier){
    val active=dog.activeAction!=null
    val stop=dog.mayBeRinging||dog.activeAction==RingAction.RING
    val presence=trackerPresence(dog,now)
    val status=presence.label
    Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface,modifier=modifier){
        Column(Modifier.fillMaxWidth().padding(9.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Avatar(model,dog,null,42.dp)
                Spacer(Modifier.weight(1f))
                IconButton(manage,modifier=manageBounds.semantics{contentDescription="Manage ${dog.name}"}){MoreIcon()}
            }
            Text(dog.name,fontSize=15.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(4.dp)){
                SignalBars(presence)
                Text(status,Modifier.weight(1f),fontSize=11.sp,maxLines=2,overflow=TextOverflow.Ellipsis,
                    color=if(presence.warning)CautionTint else if(presence.ready)SignalTint else Muted)
            }
            dog.battery?.takeIf{it.status==BatteryStatus.LOW||it.status==BatteryStatus.DEAD||(it.percent?:100)<=20}?.let{
                Text("Battery "+batteryLabel(it),color=CautionTint,fontSize=11.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
            Button({command(if(stop)RingAction.STOP else RingAction.RING)},
                ringBounds.fillMaxWidth().height(48.dp).semantics{contentDescription=if(stop)"Stop ringing ${dog.name}" else "Ring ${dog.name}"},
                shape=buttonShape,contentPadding=PaddingValues(horizontal=6.dp),
                enabled=dog.activeAction!=RingAction.STOP&&(stop||globalActive==null),
                colors=if(stop)ButtonDefaults.buttonColors(containerColor=StopButtonTint,contentColor=Color.White) else ButtonDefaults.buttonColors()){
                if(active)CircularProgressIndicator(Modifier.size(14.dp),color=Color.White,strokeWidth=2.dp)
                if(active)Spacer(Modifier.width(4.dp))
                Text(if(dog.activeAction==RingAction.STOP)"Stopping" else if(stop)"Stop" else "Ring",
                    fontWeight=FontWeight.SemiBold,fontSize=13.sp,maxLines=1)
            }
        }
    }
}
@Composable internal fun SignalBars(presence:TrackerPresence,width:Dp=20.dp,height:Dp=14.dp,modifier:Modifier=Modifier){
    val level=presence.signalLevel
    val label=presence.signalLabel
    val onTint=SignalTint
    val offTint=SubtleTint
    Canvas(modifier.size(width,height).semantics{contentDescription=label}){
        for(i in 0..3){
            val height=size.height*(i+1)/4
            drawRoundRect(if(i<level)onTint else offTint,
                Offset(i*size.width/4,size.height-height),Size(size.width/6,height),CornerRadius(1.dp.toPx()))
        }
    }
}
@Composable private fun MapContent(model:DogsModel,dogs:List<DogDisplay>,now:Long,selectedId:String?,selectId:(String)->Unit,openDetails:(String)->Unit,
    basemapAllowed:Boolean,clearingTiles:Boolean,tileNotice:String,onRequestBasemapConsent:()->Unit){
    var basemapReady by remember { mutableStateOf(false) }
    var cameraRevision by remember { mutableIntStateOf(0) }

    if(!model.mapEnabled){
        Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface){
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                Text("Find items farther away",fontSize=20.sp,fontWeight=FontWeight.SemiBold)
                Text("Tile Network reports the last known position from participating devices. These tags aren't GPS trackers.",color=Muted,fontSize=14.sp)
                Text("Optional account connection. Ring and Stop remain offline.",color=Muted,fontSize=13.sp)
                Button(model::enableMap,Modifier.fillMaxWidth().height(50.dp),shape=buttonShape){Text("Enable Tile Network map")}
            }
        }
        if(model.mapNotice.isNotBlank())Text(model.mapNotice,color=Muted,fontSize=12.sp)
        if(tileNotice.isNotBlank())Text(tileNotice,color=Muted,fontSize=12.sp)
        return
    }
    val available=dogs.filter{model.mapReport(it)!=null}
    val selected=dogs.firstOrNull{it.id==selectedId}?:available.firstOrNull()?:dogs.firstOrNull()
    val pins=available.mapNotNull{dog->model.mapReport(dog)?.let{r->
        runCatching{LocalMapPin(dog.id,MapCoordinate(r.latitude,r.longitude),r.accuracyMetres)}.getOrNull()
    }}
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
        Column(Modifier.weight(1f)){
            Text("Tile Network",fontSize=17.sp,fontWeight=FontWeight.SemiBold)
            Text("Last reported, not live GPS",color=Muted,fontSize=12.sp)
        }
        TextButton({model.refreshMap()},enabled=!model.mapBusy){
            if(model.mapBusy)CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
            else Text("Update locations",color=Focus)
        }
    }
    if(model.mapNotice.isNotBlank())Text(model.mapNotice,color=Muted,fontSize=12.sp)
    if(tileNotice.isNotBlank())Text(tileNotice,color=Muted,fontSize=12.sp)

    if(basemapAllowed&&pins.isNotEmpty()){
        EmbeddedTileMap(pins,selected?.id,cameraRevision,{ id->selectId(id);cameraRevision++ },
            { ready->basemapReady=ready },Modifier.fillMaxWidth().height(330.dp))
        // Small origin-attribution label remains visible in the app, in addition
        // to MapLibre's built-in attribution control inside the map.
        Text("OpenFreeMap · © OpenMapTiles · © OpenStreetMap contributors",color=Muted,fontSize=10.sp)
    }else if(!basemapAllowed&&pins.isNotEmpty()){
        Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface){
            Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(7.dp)){
                Text("See your items on a map",fontSize=16.sp,fontWeight=FontWeight.SemiBold)
                Text("Optional OpenFreeMap basemap. The provider sees the map area viewed, but not your tracker names or photos.",color=Muted,fontSize=12.sp)
                TextButton(onRequestBasemapConsent,enabled=!clearingTiles){Text("Enable basemap",color=Focus)}
            }
        }
    }
    // Local, horizontally scrollable item selector remains accessible even
    // without a map or if several trackers overlap at the same address.
    if(dogs.size>1)Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement=Arrangement.spacedBy(8.dp)){
        dogs.forEach{dog->
            FilterChip(selected=dog.id==selected?.id,onClick={selectId(dog.id);cameraRevision++},
                label={Text(dog.name)},modifier=Modifier.semantics{contentDescription="Select ${dog.name} on map"})
        }
    }
    if(selected!=null) {
        val report=model.mapReport(selected)
        Surface(shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surface,modifier=Modifier.fillMaxWidth()){
            Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=14.dp),
                verticalArrangement=Arrangement.spacedBy(10.dp)){
                Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
                    Box(Modifier.width(32.dp).height(4.dp).background(SubtleTint,CircleShape))
                }
                Row(verticalAlignment=Alignment.CenterVertically){
                    Avatar(model,selected,{openDetails(selected.id)})
                    Column(Modifier.weight(1f).padding(start=12.dp),verticalArrangement=Arrangement.spacedBy(3.dp)){
                        Text(selected.name,Modifier.clickable(role=Role.Button){openDetails(selected.id)}.semantics{contentDescription="View ${selected.name} details"},fontSize=20.sp,fontWeight=FontWeight.SemiBold)
                        Text(if(report==null)"No reported location" else MapGeometry.reportAge(report.reportedAt,now),
                            color=if(report!=null && now-report.reportedAt<60_000)SignalTint else Muted,fontSize=13.sp)
                        if(report!=null) {
                            Text("Tile Network · "+dateTime(report.reportedAt),color=Muted,fontSize=12.sp)
                            Text(report.accuracyMetres?.let{"Approx. ${it.toInt()} m accuracy"}?:"Accuracy unavailable",
                                color=Muted,fontSize=12.sp)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    Button({openDetails(selected.id)},Modifier.weight(1f).heightIn(min=48.dp),shape=buttonShape){Text("Details")}
                    if(report!=null)OutlinedButton({model.openMap(selected)},Modifier.weight(1f).heightIn(min=48.dp),
                        shape=buttonShape,contentPadding=PaddingValues(horizontal=8.dp,vertical=8.dp)){Text("Open in Maps")}
                }
            }
        }
    }
    // Keep every tracker visible below the map, not just the selected one.
    dogs.filter{it.id!=selected?.id}.forEach{dog->
        val report=model.mapReport(dog)
        Surface(shape=cardShape,color=MaterialTheme.colorScheme.surface,modifier=Modifier.fillMaxWidth().clickable{
            selectId(dog.id);cameraRevision++
        }){
            Row(Modifier.padding(14.dp),verticalAlignment=Alignment.CenterVertically){
                Avatar(model,dog,null)
                Column(Modifier.weight(1f).padding(start=12.dp)){
                    Text(dog.name,fontSize=16.sp,fontWeight=FontWeight.SemiBold)
                    Text(if(report==null)"No reported location" else MapGeometry.reportAge(report.reportedAt,now),color=Muted,fontSize=13.sp)
                }
                if(report!=null)TextButton({model.openMap(dog)}){Text("Open",color=Focus)}
            }
        }
    }
}
/** Optional local owner note and offline QR. Never opens the share sheet or
 * writes a shareable file until the owner explicitly taps "Share or save". */
@Composable
private fun OwnerCardDialog(model:DogsModel,dog:DogDisplay,close:()->Unit,share:(String)->Unit){
    val note=dog.ownerContactNote
    var editing by remember(dog.id,dog.assignmentRevision){mutableStateOf(note==null)}
    var draft by remember(dog.id,dog.assignmentRevision){mutableStateOf(note.orEmpty())}
    var confirmRemove by remember(dog.id,dog.assignmentRevision){mutableStateOf(false)}
    val cleaned=OwnerCard.normalizeNote(draft)
    val canSave=!model.mutationBusy&&cleaned!=null&&cleaned!=note
    val cancelEdit={ if(note==null)close() else {draft=note;editing=false} }
    when {
        !editing&&note!=null -> AlertDialog(
            onDismissRequest=close,
            title={Text("If found card")},
            text={
                Column(Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement=Arrangement.spacedBy(10.dp)){
                    Text(OwnerCard.LABEL,fontSize=13.sp,fontWeight=FontWeight.SemiBold)
                    Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center){
                        OwnerQrCode(note,Modifier.size(216.dp))
                    }
                    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(10.dp),
                        color=MaterialTheme.colorScheme.surfaceVariant){
                        Text(note,Modifier.fillMaxWidth().padding(10.dp),fontSize=15.sp)
                    }
                    Text(OwnerCard.DISCLAIMER,color=Muted,fontSize=12.sp)
                    TextButton({confirmRemove=true},enabled=!model.mutationBusy){
                        Text("Remove note",color=MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton={
                Row{
                    TextButton({draft=note;editing=true},enabled=!model.mutationBusy){Text("Edit",color=Focus)}
                    TextButton({share(note)},enabled=!model.mutationBusy){Text("Share or save",color=Focus)}
                }
            },
            dismissButton={TextButton(close){Text("Close",color=Focus)}})
        !editing&&model.mutationBusy -> AlertDialog(
            onDismissRequest={},title={Text("If found card")},
            text={Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                CircularProgressIndicator(Modifier.size(20.dp),strokeWidth=2.dp)
                Text("Saving note on this phone…")
            }},confirmButton={},dismissButton={})
        else -> AlertDialog(
            onDismissRequest=cancelEdit,
            title={Text(if(note==null)"If found card" else "If found card · edit note")},
            text={
                Column(Modifier.heightIn(max=440.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement=Arrangement.spacedBy(10.dp)){
                    Text(OwnerCard.LABEL,fontSize=13.sp,fontWeight=FontWeight.SemiBold)
                    Text(OwnerCard.DISCLAIMER,color=Muted,fontSize=12.sp)
                    OutlinedTextField(draft,{draft=OwnerCard.limitInput(it)},Modifier.fillMaxWidth(),
                        label={Text("Contact note")},
                        placeholder={Text("Name, email or phone, and a short message")},
                        minLines=3,maxLines=6,enabled=!model.mutationBusy)
                    Text("${OwnerCard.lengthOf(draft)} / ${OwnerCard.MAX_NOTE_LENGTH}",Modifier.fillMaxWidth(),
                        color=Muted,fontSize=12.sp,textAlign=TextAlign.End)
                    if(note==null)Text("Optional. Nothing is created or shared until you save, then tap Share or save.",
                        color=Muted,fontSize=12.sp)
                }
            },
            confirmButton={TextButton({model.setOwnerNote(dog,draft);editing=false},enabled=canSave){
                Text("Save",color=Focus)
            }},
            dismissButton={TextButton(cancelEdit){Text("Cancel",color=Focus)}})
    }
    if(confirmRemove)AlertDialog(
        onDismissRequest={confirmRemove=false},
        title={Text("Remove If found note?")},
        text={Text("Deletes this note and its QR from this phone. Cards or screenshots you already shared are not affected.")},
        confirmButton={TextButton({
            confirmRemove=false;model.setOwnerNote(dog,null);close()
        },enabled=!model.mutationBusy){Text("Remove",color=MaterialTheme.colorScheme.error)}},
        dismissButton={TextButton({confirmRemove=false}){Text("Cancel",color=Focus)}})
}

@Composable
private fun OwnerQrCode(note:String,modifier:Modifier=Modifier){
    val matrix=remember(note){runCatching{OwnerCard.matrix(note)}.getOrNull()}
    if(matrix==null){
        Text("Couldn't generate a QR code for this note.",color=CautionTint,fontSize=13.sp)
        return
    }
    Canvas(modifier.background(Color.White).padding(8.dp)
        .semantics{contentDescription="QR code containing only your contact note"}){
        val module=minOf(size.width,size.height)/matrix.width
        val left=(size.width-module*matrix.width)/2f
        val top=(size.height-module*matrix.height)/2f
        for(row in 0 until matrix.height)for(col in 0 until matrix.width){
            if(matrix.get(col,row))drawRect(Color.Black,Offset(left+col*module,top+row*module),
                Size(module+0.5f,module+0.5f))
        }
    }
}
internal fun dateTime(at:Long)=DateFormat.getDateTimeInstance(DateFormat.MEDIUM,DateFormat.SHORT).format(Date(at))
internal fun ageLabel(age:Long)=when{age<60->"${age}s";age<3600->"${age/60}m";age<86400->"${age/3600}h";else->"${age/86400}d"}
internal fun batteryLabel(battery:BatteryReading)=battery.percent?.let{"$it%"}?:battery.status?.name?.lowercase()?:"unknown"
internal data class TrackerCardMeta(val lastSeen:String?=null,val battery:String?=null){
    val text:String get()=listOfNotNull(lastSeen,battery).joinToString(" · ")
}
/** One supporting line for the main list card: exact last-seen age when the
 * status line does not already say it, plus battery only when known low/dead. */
internal fun trackerCardMeta(dog:DogDisplay,now:Long,status:String):TrackerCardMeta?{
    val seen=PresenceFreshness.age(dog.seenAt,now)
        ?.takeIf{status!=PresenceFreshness.observationLabel(dog.seenAt,now)}
        ?.let{age->if(age<1_000L)"Last seen just now" else "Last seen ${PresenceFreshness.ageLabel(age)}"}
    val battery=dog.battery
        ?.takeIf{it.status==BatteryStatus.LOW||it.status==BatteryStatus.DEAD||(it.percent?:100)<=20}
        ?.let{b->
            val state=when{
                b.status==BatteryStatus.DEAD->"Dead"
                b.status==BatteryStatus.LOW||(b.percent?:100)<=20->"Low"
                else->null
            }
            "Battery "+listOfNotNull(state,b.percent?.let{"$it%"}).joinToString(" ")
        }
    return TrackerCardMeta(seen,battery).takeIf{it.lastSeen!=null||it.battery!=null}
}
