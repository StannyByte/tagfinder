package dev.stannybyte.tiledogs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

private val detailPanelShape = RoundedCornerShape(14.dp)
private val detailButtonShape = RoundedCornerShape(10.dp)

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
) {
    DisposableEffect(dog.id, dog.assignmentRevision) {
        model.openTrackerActivity(dog)
        onDispose { model.closeTrackerActivity() }
    }
    val events = model.trackerActivity(dog).sortedByDescending { it.occurredAt }
    val report = model.mapReport(dog)
    val history = model.vendorHistory(dog)
    var confirmClear by remember(dog.id, dog.assignmentRevision) { mutableStateOf(false) }
    var eventLimit by remember(dog.id) { mutableIntStateOf(3) }
    val stop = dog.mayBeRinging || dog.activeAction == RingAction.RING || dog.activeAction == RingAction.STOP
    val presence = trackerPresence(dog, now)
    val status = presence.label

    ModalBottomSheet(onDismissRequest = close, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 20.dp)
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Avatar(model,dog,null,64.dp)
                Column(Modifier.weight(1f).padding(start=12.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                        Text(dog.name,Modifier.weight(1f),fontSize=23.sp,fontWeight=FontWeight.Bold)
                        TextButton(close,contentPadding=PaddingValues(horizontal=8.dp,vertical=4.dp)){Text("Close",color=Focus)}
                    }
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
            }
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

            // Quick facts fit two columns rather than a tall label/value wall.
            DetailPanel {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)){
                    DetailFact("Last seen",dog.seenAt?.let(::dateTime) ?: "Not seen yet",Modifier.weight(1f))
                    DetailFact("Battery",dog.battery?.let(::batteryLabel) ?: "Unknown",Modifier.weight(1f))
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
            DetailPanel {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                    Text("Location",Modifier.weight(1f),fontSize=17.sp,fontWeight=FontWeight.SemiBold)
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
                    TextButton(openMapTab){Text(if(model.mapEnabled)"Go to Map" else "Set up Map",color=Focus)}
                }
                if(model.mapEnabled){
                    HorizontalDivider(color=MaterialTheme.colorScheme.outline)
                    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                            Text("Location history",fontWeight=FontWeight.SemiBold,fontSize=15.sp)
                            Text("24h · Reported positions",color=Muted,fontSize=12.sp)
                        }
                        TextButton({model.loadLocationHistory(dog)},enabled=!model.historyBusy&&!model.mapBusy){
                            if(model.historyBusy)CircularProgressIndicator(Modifier.size(17.dp),strokeWidth=2.dp)
                            else Text(if(history==null)"Load" else "Update",color=Focus)
                        }
                    }
                    if(history!=null)HistoryPointList(model,dog,history)
                }
                if(model.historyNotice.isNotBlank())Text(model.historyNotice,fontSize=13.sp)
            }
            Text("Recent activity",fontSize=17.sp,fontWeight=FontWeight.SemiBold)
            when {
                model.activityLoading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                events.isEmpty() -> Text("No activity recorded on this phone yet.",color=Muted,fontSize=13.sp)
                else -> {
                    DetailPanel {
                        events.take(eventLimit).forEachIndexed{index,entry->
                            if(index>0)HorizontalDivider(color=MaterialTheme.colorScheme.outline)
                            ActivityRow(model,dog,entry)
                        }
                        if(events.size>eventLimit) TextButton({eventLimit+=6}){Text("Show more activity",color=Focus)}
                    }
                }
            }
            if(history!=null||events.any{it.kind!=TrackerActivityKind.NEARBY_SEEN})
                TextButton({confirmClear=true},enabled=!model.historyBusy&&!model.mapBusy){Text("Clear history",color=Muted)}
            Spacer(Modifier.height(4.dp))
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
            LoginFields(model.historyBusy,{email,password->model.loadLocationHistory(dog,email,password)},
                description="Sign in to your Tile account to request this tracker's available location reports for the last 24 hours.")
        },confirmButton={},dismissButton={TextButton(model::cancelHistorySignIn){Text("Cancel",color=Focus)}})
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
            TextButton({model.openHistoryMap(dog,point)},contentPadding=PaddingValues(horizontal=6.dp)){Text("Map",color=Focus)}
        }
    }
}

@Composable
private fun HistoryPointList(model:DogsModel,dog:DogDisplay,history:TileHistorySnapshot){
    val points=remember(history){history.points.sortedByDescending{it.reportedAt}}
    var visible by remember(history.fetchedAt){mutableIntStateOf(4)}
    var selected by remember(history.fetchedAt){mutableStateOf<Int?>(null)}
    Text("Retrieved ${dateTime(history.fetchedAt)}",color=Muted,fontSize=12.sp)
    Text("${dateTime(history.rangeStart)} – ${dateTime(history.rangeEnd)}",color=Muted,fontSize=12.sp)
    if(history.truncated)Text("Tile returned more reports than the available display limit.",color=CautionTint,fontSize=12.sp)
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
                    if(selected==index)Text("Tile Network report",color=Muted,fontSize=12.sp)
                    if(selected==index)TextButton({model.openHistoryMap(dog,point.asReport(history.fetchedAt))}){
                        Text("Open report in Maps",color=Focus)
                    }
                }
            }
        }
    }
    if(points.size>visible)TextButton({visible+=8}){Text("Show more reports",color=Focus)}
}
