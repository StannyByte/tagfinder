package dev.stannybyte.tiledogs

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Native RemoteViews keeps the widget tiny and dependency-free. The only
 * persisted widget data is appWidgetId -> stable public dog UUID.
 * No polling, Bluetooth scans, background ringing, account credentials or
 * tracker transport identifiers. All refreshes are local metadata only.
 */
internal object DogWidgets {
    const val ACTION_COMMAND = "dev.stannybyte.tiledogs.widget.COMMAND"
    private const val PREFS = "tile_dogs_widget_bindings"
    private val lock = Mutex()
    private val preferenceKey = { id: Int -> "dog_$id" }

    private fun component(context: Context) = ComponentName(context, DogWidgetProvider::class.java)
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    internal fun runtime(context: Context) =
        (context.applicationContext as? DogWidgetRuntimeProvider)?.dogWidgetRuntime

    fun ownWidget(context: Context, id: Int) = id > 0 &&
        AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider == component(context)

    fun boundId(context: Context, widgetId: Int): String? =
        prefs(context).getString(preferenceKey(widgetId), null)?.takeIf(DogWidgetTarget::validDogId)

    /** Called on explicit configuration selection, not from a broadcast or a command. */
    suspend fun configure(context: Context, id: Int, dogId: String): Boolean = lock.withLock {
        if (!ownWidget(context, id) || !DogWidgetTarget.validDogId(dogId)) return@withLock false
        val rt = runtime(context) ?: return@withLock false
        val profile = rt.profiles().singleOrNull { it.id == dogId } ?: return@withLock false
        val saved = withContext(Dispatchers.IO) {
            prefs(context).edit().putString(preferenceKey(id), dogId).commit()
        }
        if (saved) render(context, id, profile, rt.states.value[dogId])
        saved
    }

    suspend fun forget(context: Context, ids: IntArray) = lock.withLock {
        withContext(Dispatchers.IO) {
            val edit = prefs(context).edit()
            ids.forEach { edit.remove(preferenceKey(it)) }
            edit.commit()
        }
    }

    /** System calls onRestored immediately followed by onUpdate in the same
     * broadcast. Invalidate synchronously in memory; onUpdate owns goAsync. */
    fun invalidateRestored(context: Context, ids: IntArray) {
        val edit = prefs(context).edit()
        ids.forEach { edit.remove(preferenceKey(it)) }
        edit.apply()
    }

    /**
     * Integrator calls after any profile/assignment change or meaningful command
     * state transition. Only this provider's installed widgets are touched.
     * Non-interactive updates must never initiate a scan or command.
     */
    suspend fun refresh(context: Context, ids: IntArray? = null): Unit = lock.withLock {
        val manager = AppWidgetManager.getInstance(context)
        val own = manager.getAppWidgetIds(component(context)).toSet()
        val targets = (ids ?: own.toIntArray()).filter { it in own }
        if (targets.isEmpty()) return@withLock
        val rt = runtime(context)
        val profiles = try { rt?.profiles().orEmpty().associateBy { it.id } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            // A temporary vault error isn't proof that a dog was removed.
            targets.forEach { id -> render(context, id, null, null, unavailable = true) }
            return@withLock
        }
        val states = rt?.states?.value.orEmpty()
        val missing = mutableListOf<Int>()
        for (id in targets) {
            val bound = boundId(context, id)
            val profile = bound?.let(profiles::get)
            if (rt != null && bound != null && profile == null) missing.add(id)
            render(context, id, profile, profile?.let { states[it.id] }, unavailable = rt == null)
        }
        // Never retain a mapping to a removed dog; selecting a new widget is explicit.
        if (missing.isNotEmpty()) withContext(Dispatchers.IO) {
            val edit = prefs(context).edit()
            missing.forEach { edit.remove(preferenceKey(it)) }
            edit.commit()
        }
    }

    private fun configureIntent(context: Context, widgetId: Int): PendingIntent {
        val intent = Intent(context, DogWidgetConfigureActivity::class.java)
            .setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
            .setData(Uri.parse("tiledogs-widget://configure/$widgetId"))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        return activityIntent(context, widgetId, intent)
    }

    private fun commandIntent(context: Context, target: DogWidgetTarget): PendingIntent {
        val intent = Intent(context, DogWidgetActionActivity::class.java)
            .setAction(ACTION_COMMAND)
            .setData(Uri.parse(target.uri()))
        // Component + action + URI (id, UUID, revision, verb) distinguish
        // every widget and every exact assignment, even across substitutions.
        return activityIntent(context, target.widgetId, intent)
    }

    private fun activityIntent(context: Context, id: Int, intent: Intent): PendingIntent {
        // Direct activity PendingIntent: the launcher has foreground activity
        // privileges on a user's widget click. We do not delegate our own
        // background activity privileges or use a broadcast trampoline.
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun render(
        context: Context, id: Int, profile: DogProfile?, state: WidgetCommandState?,
        unavailable: Boolean = false,
    ) {
        val views = RemoteViews(context.packageName, R.layout.dog_widget)
        if (profile == null || !DogWidgetTarget.validDogId(profile.id) || profile.assignmentRevision < 0) {
            views.setTextViewText(R.id.widget_dog_name, if (unavailable) "Trackers unavailable" else "Tag Finder")
            views.setViewVisibility(R.id.widget_actions, View.GONE)
            views.setViewVisibility(R.id.widget_configure, View.VISIBLE)
            views.setOnClickPendingIntent(R.id.widget_configure, configureIntent(context, id))
        } else {
            views.setTextViewText(R.id.widget_dog_name, profile.name)
            // The tiny launcher surface always has explicit Ring and Stop.
            // The foreground panel displays live progress; no cached audible
            // or proximity claim is left behind on the launcher.
            views.setViewVisibility(R.id.widget_configure, View.GONE)
            views.setViewVisibility(R.id.widget_actions, View.VISIBLE)
            for ((viewId, action) in listOf(R.id.widget_ring to RingAction.RING, R.id.widget_stop to RingAction.STOP)) {
                val target = DogWidgetTarget(id, profile.id, profile.assignmentRevision, action)
                views.setOnClickPendingIntent(viewId, commandIntent(context, target))
                views.setContentDescription(viewId, if (action == RingAction.RING) "Ring ${profile.name}"
                    else if (state?.mayBeRinging == true) "Stop ${profile.name}; a previous ring may still be active"
                    else "Stop ${profile.name}")
            }
        }
        AppWidgetManager.getInstance(context).updateAppWidget(id, views)
    }
}

/** Non-exported provider; only Android's widget system supplies the broadcasts.
 * Delegate metadata work to a bounded goAsync scope and always finish it. */
class DogWidgetProvider : AppWidgetProvider() {
    private fun localWork(block: suspend () -> Unit) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try { withTimeoutOrNull(7_000L) { block() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* No UI/logging of widget binding IDs or account data. */ }
            finally { pending.finish() }
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) =
        localWork { DogWidgets.refresh(context.applicationContext, appWidgetIds) }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) =
        localWork { DogWidgets.forget(context.applicationContext, appWidgetIds) }

    override fun onRestored(context: Context, oldWidgetIds: IntArray, newWidgetIds: IntArray) {
        // The grant vault is deliberately not restored across devices. Require
        // visible reconfiguration rather than rebind to an assumed dog.
        DogWidgets.invalidateRestored(context.applicationContext, oldWidgetIds + newWidgetIds)
    }
}
