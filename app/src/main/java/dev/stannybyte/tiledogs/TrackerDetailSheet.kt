package dev.stannybyte.tiledogs

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

private val detailPanelShape = RoundedCornerShape(14.dp)
private val detailButtonShape = RoundedCornerShape(10.dp)

/** In-sheet pages keep the detail overview short without adding navigation. */
private enum class DetailPage { MAIN, DEVICE, HISTORY, ACTIVITY }

/** Current item only. No location request until an explicit load; no tracker
 * identity/coordinates in logs, no inferred routes, and no GPS assumptions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrackerDetailSheet(
    model: DogsModel,
    dog: DogDisplay,
    now: Long,
    close: () -> Unit,
    manage: () -> Unit,
    openMapTab: () -> Unit,
    command: (RingAction) -> Unit,
    refreshNearby: () -> Unit,
) {
    DisposableEffect(dog.id, dog.assignmentRevision) {
        model.openTrackerActivity(dog)
        onDispose { model.stopNearby(dog);model.closeTrackerActivity() }
    }
    val events = model.trackerActivity(dog).sortedByDescending { it.occurredAt }
    val report = model.mapReport(dog)
    val history = model.vendorHistory(dog)
    var historyRange by remember(dog.id, dog.assignmentRevision) {
        mutableStateOf(history?.range ?: TileHistoryRange.DEFAULT)
    }
    var confirmClear by remember(dog.id, dog.assignmentRevision) { mutableStateOf(false) }
    var eventLimit by remember(dog.id) { mutableIntStateOf(3) }
    var page by remember(dog.id, dog.assignmentRevision) { mutableStateOf(DetailPage.MAIN) }
    val scroll = rememberScrollState()
    LaunchedEffect(page, dog.id, dog.assignmentRevision) { scroll.scrollTo(0) }
    val stop = dog.mayBeRinging || dog.activeAction == RingAction.RING || dog.activeAction == RingAction.STOP
    val presence = trackerPresence(dog, now)
    val status = presence.label
    val hasDeviceInfo = dog.deviceInfo?.let(::hasDisplayableDeviceInfo) == true
    val canClearHistory = history != null || events.any { it.kind != TrackerActivityKind.NEARBY_SEEN }
    val activitySummary = when {
        model.activityLoading -> "Loading…"
        events.isEmpty() -> "No activity recorded on this phone yet."
        else -> "${events.size} recorded on this phone"
    }

    ModalBottomSheet(onDismissRequest = close, containerColor = MaterialTheme.colorScheme.surface) {
        BackHandler(enabled = page != DetailPage.MAIN) { page = DetailPage.MAIN }
        PullToRefreshBox(isRefreshing=model.refreshing,onRefresh=refreshNearby,modifier=Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 20.dp)
            .verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when(page){
                DetailPage.MAIN -> {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(model,dog,null,56.dp)
                        Column(Modifier.weight(1f).padding(start=12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            Text(dog.name,fontSize=22.sp,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                SignalBars(presence,width=28.dp,height=18.dp)
                                Text(status,Modifier.weight(1f),fontSize=13.sp,
                                    color=when {
                                        dog.mayBeRinging || presence.warning -> CautionTint
                                        presence.ready -> SignalTint
                                        else -> Muted
                                    })
                            }
                        }
                        TextButton(close,contentPadding=PaddingValues(horizontal=8.dp,vertical=4.dp),
                            modifier=Modifier.heightIn(min=48.dp)){Text("Close",color=Focus)}
                    }

                    // Find nearby stays the primary entry point, above Ring/Manage.
                    NearbyPanel(model,dog,stop)

                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Button({command(if(stop)RingAction.STOP else RingAction.RING)},
                            Modifier.weight(1f).heightIn(min=48.dp).semantics{
                                contentDescription=if(stop)"Stop ringing ${dog.name}" else "Ring ${dog.name}"
                            },shape=detailButtonShape,
                            enabled=dog.activeAction!=RingAction.STOP&&(stop||model.activeDog==null),
                            colors=if(stop)ButtonDefaults.buttonColors(containerColor=StopButtonTint,contentColor=Color.White)
                                else ButtonDefaults.buttonColors()){
                            Text(if(stop)"Stop" else "Ring",fontWeight=FontWeight.SemiBold)
                        }
                        OutlinedButton(manage,Modifier.weight(1f).heightIn(min=48.dp),shape=detailButtonShape){
                            Text("Manage")
                        }
                    }

                    // Compact summary facts; acknowledgements stay visible without a
                    // separate card for each.
                    DetailPanel {
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)){
                            DetailFact("Last seen",dog.seenAt?.let(::dateTime) ?: "Not seen yet",Modifier.weight(1f))
                            DetailFact("Battery",dog.battery?.let(::batteryLabel) ?: "Unknown",Modifier.weight(1f))
                        }
                        dog.localBatteryReplacedAt?.let{
                            Text("Battery replaced (your note): "+java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
                                .format(java.util.Date(it)),color=Muted,fontSize=12.sp)
                        }
                        val ring=events.firstOrNull{it.kind==TrackerActivityKind.RING_ACK}
                        val stopAck=events.firstOrNull{it.kind==TrackerActivityKind.STOP_ACK}
                        if(ring!=null||stopAck!=null){
                            HorizontalDivider(color=MaterialTheme.colorScheme.outline)
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)){
                                if(ring!=null)DetailFact("Ring acknowledged",dateTime(ring.occurredAt),Modifier.weight(1f))
                                if(stopAck!=null)DetailFact("Stop acknowledged",dateTime(stopAck.occurredAt),Modifier.weight(1f))
                            }
                        }
                    }

                    // Latest location summary only; history lives on its own page.
                    DetailPanel {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                            Text("Latest location",Modifier.weight(1f),fontSize=17.sp,fontWeight=FontWeight.SemiBold)
                            if(report!=null)Text("Tile Network",color=Focus,fontSize=12.sp,fontWeight=FontWeight.Medium)
                        }
                        if(report!=null){
                            Text(MapGeometry.reportAge(report.reportedAt,now),fontWeight=FontWeight.SemiBold,fontSize=19.sp)
                            Text(dateTime(report.reportedAt)+
                                (report.accuracyMetres?.let{" · Approx. ${it.toInt()} m"}?:""),fontSize=13.sp)
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                Button(openMapTab,Modifier.weight(1f).heightIn(min=48.dp),shape=detailButtonShape,
                                    contentPadding=PaddingValues(horizontal=8.dp,vertical=8.dp)){Text("Show on Map")}
                                OutlinedButton({model.openMap(dog)},Modifier.weight(1f).heightIn(min=48.dp),shape=detailButtonShape,
                                    contentPadding=PaddingValues(horizontal=8.dp,vertical=8.dp)){Text("Open in Maps")}
                            }
                        }else{
                            Text(if(model.mapEnabled)"No reported location yet." else "Tile Network not enabled.",
                                fontSize=14.sp)
                            TextButton(openMapTab,modifier=Modifier.heightIn(min=48.dp)){Text(if(model.mapEnabled)"Go to Map" else "Set up Map",color=Focus)}
                        }
                    }

                    // Short navigation rows open dedicated in-sheet pages.
                    DetailPanel {
                        if(hasDeviceInfo){
                            DetailNavRow("Device info",
                                dog.deviceInfo?.let{it.model ?: it.family} ?: "Account details"){page=DetailPage.DEVICE}
                        }
                        if(hasDeviceInfo&&model.mapEnabled)HorizontalDivider(color=MaterialTheme.colorScheme.outline)
                        if(model.mapEnabled){
                            DetailNavRow("Location history","Tile Network · 24h, 7d, 30d"){page=DetailPage.HISTORY}
                        }
                        if(hasDeviceInfo||model.mapEnabled)HorizontalDivider(color=MaterialTheme.colorScheme.outline)
                        DetailNavRow("Recent activity",activitySummary){page=DetailPage.ACTIVITY}
                    }
                    Spacer(Modifier.height(4.dp))
                }

                DetailPage.DEVICE -> {
                    DetailSubpageHeader("Device info"){page=DetailPage.MAIN}
                    dog.deviceInfo?.let { DeviceInformationPanel(it,dog.id,dog.assignmentRevision,showTitle=false) }
                    Spacer(Modifier.height(4.dp))
                }

                DetailPage.HISTORY -> {
                    DetailSubpageHeader("Location history"){page=DetailPage.MAIN}
                    DetailPanel {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                                Text("Reports",fontWeight=FontWeight.SemiBold,fontSize=15.sp)
                                Text("Tile Network · no accuracy reported",color=Muted,fontSize=12.sp)
                            }
                            TextButton({model.loadLocationHistory(dog,range=historyRange)},
                                enabled=!model.historyBusy&&!model.mapBusy,
                                modifier=Modifier.heightIn(min=48.dp)){
                                if(model.historyBusy)CircularProgressIndicator(Modifier.size(17.dp),strokeWidth=2.dp)
                                else Text(if(history==null)"Load" else "Update",color=Focus)
                            }
                        }
                        Row(Modifier.fillMaxWidth().selectableGroup(),horizontalArrangement=Arrangement.spacedBy(8.dp)){
                            TileHistoryRange.entries.forEach{choice->
                                FilterChip(selected=historyRange==choice,onClick={
                                    if(historyRange!=choice){historyRange=choice;model.clearHistoryNotice()}
                                },enabled=!model.historyBusy&&!model.mapBusy,label={Text(choice.shortLabel)})
                            }
                        }
                        if(history!=null)HistoryPointList(model,dog,history)
                        else Text("Choose a period and load reports from Tile Network.",color=Muted,fontSize=13.sp)
                        if(model.historyNotice.isNotBlank())Text(model.historyNotice,fontSize=13.sp)
                    }
                    if(canClearHistory)
                        TextButton({confirmClear=true},enabled=!model.historyBusy&&!model.mapBusy,
                            modifier=Modifier.heightIn(min=48.dp)){Text("Clear history",color=Muted)}
                    Spacer(Modifier.height(4.dp))
                }

                DetailPage.ACTIVITY -> {
                    DetailSubpageHeader("Recent activity"){page=DetailPage.MAIN}
                    when {
                        model.activityLoading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        events.isEmpty() -> DetailPanel {
                            Text("No activity recorded on this phone yet.",color=Muted,fontSize=13.sp)
                        }
                        else -> DetailPanel {
                            events.take(eventLimit).forEachIndexed{index,entry->
                                if(index>0)HorizontalDivider(color=MaterialTheme.colorScheme.outline)
                                ActivityRow(model,dog,entry)
                            }
                            if(events.size>eventLimit) TextButton({eventLimit+=6},
                                modifier=Modifier.heightIn(min=48.dp)){Text("Show more activity",color=Focus)}
                        }
                    }
                    if(canClearHistory)
                        TextButton({confirmClear=true},enabled=!model.historyBusy&&!model.mapBusy,
                            modifier=Modifier.heightIn(min=48.dp)){Text("Clear history",color=Muted)}
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
        }
    }

    if(confirmClear)AlertDialog(onDismissRequest={confirmClear=false},
        title={Text("Clear this tracker's history?")},
        text={Text("Removes history saved by Tag Finder. The current location and last nearby observation remain. It does not delete reports held by Tile.")},
        confirmButton={TextButton({confirmClear=false;model.clearTrackerActivity(dog)}){Text("Clear",color=MaterialTheme.colorScheme.error)}},
        dismissButton={TextButton({confirmClear=false}){Text("Cancel",color=Focus)}})

    if(model.historyNeedsSignIn)AlertDialog(onDismissRequest=model::cancelHistorySignIn,
        properties=DialogProperties(securePolicy=SecureFlagPolicy.SecureOn),
        title={Text("Connect Tile Network")},
        text={
            LoginFields(model.historyBusy,{email,password->model.loadLocationHistory(dog,email,password,historyRange)},
                description="Sign in to your Tile account to request this tracker's available location reports for the ${historyRange.description}.")
        },confirmButton={},dismissButton={TextButton(model::cancelHistorySignIn){Text("Cancel",color=Focus)}})
}

@Composable
private fun NearbyPanel(model:DogsModel,dog:DogDisplay,ringing:Boolean){
    val current by model.nearbySearch.collectAsState()
    val search=current?.takeIf{it.target==ReadyAssignment(dog.id,dog.assignmentRevision)}
    val active=search?.running==true
    DetailPanel {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            Text("Find nearby",Modifier.weight(1f),fontSize=17.sp,fontWeight=FontWeight.SemiBold)
            if(active)Text("Searching",color=SignalTint,fontSize=12.sp,fontWeight=FontWeight.Medium)
        }
        Text(search?.message?:"Walk toward your tracker. The signal guide changes as you get closer; nothing rings.",
            color=Muted,fontSize=13.sp)
        if(active){
            val level=search?.level?:0
            if(level>0){
                Row(Modifier.fillMaxWidth().semantics{contentDescription="Signal strength $level of 4"},
                    horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    repeat(4){index->Surface(modifier=Modifier.weight(1f).height(12.dp),shape=detailButtonShape,
                        color=if(index<level)SignalTint else MaterialTheme.colorScheme.outline){ } }
                }
            }
            search?.trend?.let{Text(it.label,fontSize=13.sp,fontWeight=FontWeight.Medium,color=SignalTint)}
        }
        if(active){
            OutlinedButton({model.stopNearby(dog)},Modifier.fillMaxWidth().heightIn(min=48.dp),shape=detailButtonShape){
                Text("End search")
            }
        }else{
            FilledTonalButton({model.startNearby(dog)},Modifier.fillMaxWidth().heightIn(min=48.dp),
                shape=detailButtonShape,enabled=!ringing&&model.activeDog==null&&!model.mutationBusy){
                Text("Start search")
            }
        }
    }
}

@Composable
private fun DetailSubpageHeader(title:String,back:()->Unit){
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)){
        TextButton(back,contentPadding=PaddingValues(horizontal=4.dp,vertical=4.dp),
            modifier=Modifier.heightIn(min=48.dp).semantics{contentDescription="Back"}){
            Text("Back",color=Focus)
        }
        Text(title,Modifier.weight(1f),fontSize=20.sp,fontWeight=FontWeight.SemiBold,
            maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}

@Composable
private fun DetailNavRow(title:String,subtitle:String,onClick:()->Unit){
    Row(Modifier.fillMaxWidth().heightIn(min=56.dp).clickable(role=Role.Button,onClick=onClick),
        verticalAlignment=Alignment.CenterVertically){
        Column(Modifier.weight(1f).padding(vertical=8.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
            Text(title,fontSize=16.sp,fontWeight=FontWeight.SemiBold)
            Text(subtitle,color=Muted,fontSize=12.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
        Text("›",color=Muted,fontSize=24.sp,modifier=Modifier.padding(start=8.dp))
    }
}

private fun hasDisplayableDeviceInfo(info:TrackerDeviceInfo):Boolean{
    val warnings = listOfNotNull(
        if(info.lost==true) "Marked lost" else null,
        if(info.hidden==true) "Hidden in account" else null,
        if(info.inactive==true) "Reported inactive" else null
    )
    val hasVersions=info.hardware!=null||info.firmware!=null
    return info.model!=null||info.family!=null||info.batteryReplacedAt!=null||hasVersions||warnings.isNotEmpty()
}

/** Plain owner-account product info, not a live radio or capability indicator.
 * Keep it in its own page; never add additional cards to the main tracker list. */
@Composable
private fun DeviceInformationPanel(info:TrackerDeviceInfo, id:String, revision:Long, showTitle:Boolean=true){
    var expanded by remember(id,revision){mutableStateOf(false)}
    val warnings = listOfNotNull(
        if(info.lost==true) "Marked lost" else null,
        if(info.hidden==true) "Hidden in account" else null,
        if(info.inactive==true) "Reported inactive" else null
    )
    val hasVersions=info.hardware!=null||info.firmware!=null
    if(!hasDisplayableDeviceInfo(info))return
    DetailPanel {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            Column(Modifier.weight(1f)){
                if(showTitle)Text("Device info",fontSize=17.sp,fontWeight=FontWeight.SemiBold)
                val name=info.model ?: info.family
                if(name!=null)Text(name,color=if(showTitle)Muted else MaterialTheme.colorScheme.onSurface,
                    fontSize=if(showTitle)13.sp else 16.sp,
                    fontWeight=if(showTitle)FontWeight.Normal else FontWeight.SemiBold)
            }
            if(hasVersions || (info.family!=null && info.model!=null))
                TextButton({expanded=!expanded},modifier=Modifier.heightIn(min=48.dp)){
                    Text(if(expanded)"Less" else "More details",color=Focus)
                }
        }
        info.batteryReplacedAt?.let{
            Text("Battery replaced: "+java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
                .format(java.util.Date(it)),fontSize=13.sp)
        }
        if(warnings.isNotEmpty()){
            Text(warnings.joinToString(" · "),color=CautionTint,fontSize=13.sp)
            if(info.lost==true)info.lostAt?.let{Text("Marked lost: "+dateTime(it),color=Muted,fontSize=12.sp)}
        }
        if(expanded){
            HorizontalDivider()
            if(info.family!=null&&info.model!=null) Text("Reported type: "+info.family,fontSize=13.sp)
            info.hardware?.let{Text("Hardware: "+it,fontSize=13.sp)}
            info.firmware?.let{Text("Firmware: "+it,fontSize=13.sp)}
        }
        Text("Account checked "+dateTime(info.fetchedAt),color=Muted,fontSize=12.sp)
    }
}

@Composable
private fun DetailPanel(content:@Composable ColumnScope.()->Unit){
    Surface(Modifier.fillMaxWidth(),shape=detailPanelShape,color=MaterialTheme.colorScheme.surfaceVariant){
        Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp),content=content)
    }
}

@Composable
private fun DetailFact(label:String,value:String,modifier:Modifier=Modifier){
    Column(modifier,verticalArrangement=Arrangement.spacedBy(4.dp)){
        Text(label,color=Muted,fontSize=12.sp)
        Text(value,fontSize=15.sp,fontWeight=FontWeight.SemiBold)
    }
}

@Composable
private fun ActivityRow(model:DogsModel,dog:DogDisplay,entry:TrackerActivityEntry){
    val title=when(entry.kind){
        TrackerActivityKind.RING_ACK -> "Ring acknowledged"
        TrackerActivityKind.STOP_ACK -> if(entry.automatic)"Automatic Stop acknowledged" else "Stop acknowledged"
        TrackerActivityKind.NEARBY_SEEN -> "Seen nearby"
        TrackerActivityKind.TILE_NETWORK_REPORT -> "Tile Network report"
    }
    Row(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically){
        Surface(shape=RoundedCornerShape(8.dp),color=SelectedTab){
            Box(Modifier.size(32.dp),contentAlignment=Alignment.Center){
                Text(when(entry.kind){
                    TrackerActivityKind.RING_ACK -> "R"
                    TrackerActivityKind.STOP_ACK -> "S"
                    TrackerActivityKind.NEARBY_SEEN -> "•"
                    TrackerActivityKind.TILE_NETWORK_REPORT -> "↗"
                },color=Focus,fontWeight=FontWeight.Bold,fontSize=17.sp)
            }
        }
        Column(Modifier.weight(1f).padding(start=10.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
            Text(title,fontSize=14.sp,fontWeight=FontWeight.Medium)
            Text(dateTime(entry.occurredAt),color=Muted,fontSize=12.sp)
            entry.accuracyMetres?.let{Text("Approx. ${it.toInt()} m accuracy",color=Muted,fontSize=12.sp)}
        }
        entry.report?.let{point->
            TextButton({model.openHistoryMap(dog,point)},contentPadding=PaddingValues(horizontal=6.dp),
                modifier=Modifier.heightIn(min=48.dp)){Text("Map",color=Focus)}
        }
    }
}

@Composable
private fun HistoryPointList(model:DogsModel,dog:DogDisplay,history:TileHistorySnapshot){
    val points=remember(history){history.points.sortedByDescending{it.reportedAt}}
    var visible by remember(history.fetchedAt){mutableIntStateOf(4)}
    var selected by remember(history.fetchedAt){mutableStateOf<Int?>(null)}
    val rangeLabel=history.range?.shortLabel ?: "Selected period"
    val total=history.providerPoints
    val count=when{
        total!=null&&total>points.size -> "${points.size} of $total points"
        points.size==1 -> "1 point"
        else -> "${points.size} points"
    }
    Text("$rangeLabel · ${dateTime(history.rangeStart)} – ${dateTime(history.rangeEnd)}",color=Muted,fontSize=12.sp)
    Text("Tile Network · $count · retrieved ${dateTime(history.fetchedAt)}",color=Muted,fontSize=12.sp)
    if(history.truncated)Text("Tile returned more points than the ${TileHistoryCodec.MAX_POINTS}-point limit; keeping the newest.",color=CautionTint,fontSize=12.sp)
    if(history.providerComplete==false)Text("Tile marked this history as partial.",color=CautionTint,fontSize=12.sp)
    if(points.isEmpty()){
        Text("No location reports returned for this period.",color=Muted,fontSize=13.sp)
        return
    }
    Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement=Arrangement.spacedBy(4.dp)){
        points.take(visible).forEachIndexed { index,point ->
            Surface(shape=RoundedCornerShape(10.dp),
                color=if(selected==index)SelectedTab else MaterialTheme.colorScheme.surface){
                Column(Modifier.fillMaxWidth().selectable(selected==index,role=Role.RadioButton,
                    onClick={selected=if(selected==index)null else index}).padding(11.dp),
                    verticalArrangement=Arrangement.spacedBy(3.dp)){
                    Text(dateTime(point.reportedAt),fontSize=14.sp,fontWeight=FontWeight.Medium)
                    if(selected==index)Text("Tile Network · accuracy not reported",color=Muted,fontSize=12.sp)
                    if(selected==index)TextButton({model.openHistoryMap(dog,point.asReport(history.fetchedAt))},
                        modifier=Modifier.heightIn(min=48.dp)){
                        Text("Open report in Maps",color=Focus)
                    }
                }
            }
        }
    }
    if(points.size>visible)TextButton({visible+=8},modifier=Modifier.heightIn(min=48.dp)){Text("Show more reports",color=Focus)}
}
