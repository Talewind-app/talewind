package app.talewind.wear

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.talewind.watch.WatchDo
import app.talewind.watch.WatchNow
import app.talewind.watch.WatchPath
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

sealed class Phone {
    data object Looking : Phone()
    data object Away : Phone()
    data class Here(val now: WatchNow) : Phone()
}

/** Talewind on the phone, as the watch knows it. */
class PhoneLink(app: Application) : AndroidViewModel(app) {
    val phone = MutableStateFlow<Phone>(Phone.Looking)

    /** Something to tell the person, for a moment. */
    val message = MutableStateFlow<String?>(null)

    /** What the phone last said, and when. */
    private var heard: Pair<WatchNow, Long>? = null

    private val heardData = DataClient.OnDataChangedListener { events ->
        for (e in events) {
            if (e.type != DataEvent.TYPE_CHANGED || e.dataItem.uri.path != WatchPath.NOW) continue
            val now = e.dataItem.data?.let(WatchNow::from)
            if (now == null) {
                message.value = "Update Talewind on your phone and watch."
            } else {
                heard = now to SystemClock.elapsedRealtime()
                phone.value = Phone.Here(now)
            }
        }
    }
    private val heardMessage = MessageClient.OnMessageReceivedListener { m ->
        if (m.path == WatchPath.OPEN_PHONE) message.value = "Open Talewind on your phone first."
    }

    init {
        // Between messages, the watch counts along by itself.
        viewModelScope.launch {
            while (true) {
                delay(500)
                val (now, at) = heard ?: continue
                if (phone.value is Phone.Here) phone.value = Phone.Here(now.after((SystemClock.elapsedRealtime() - at) / 1000.0))
            }
        }
    }

    /** While the app is on screen. */
    fun start() {
        Wearable.getDataClient(getApplication<Application>()).addListener(heardData)
        Wearable.getMessageClient(getApplication<Application>()).addListener(heardMessage)
        phone.value = Phone.Looking
        send(WatchPath.LOOK, null)
    }

    fun stop() {
        Wearable.getDataClient(getApplication<Application>()).removeListener(heardData)
        Wearable.getMessageClient(getApplication<Application>()).removeListener(heardMessage)
    }

    fun tell(what: WatchDo, sleep: Int = 0) = send(WatchPath.DO, what.toBytes(sleep))

    private fun send(path: String, data: ByteArray?) = viewModelScope.launch {
        val app = getApplication<Application>()
        try {
            val phones = Wearable.getCapabilityClient(app).getCapability(WatchPath.PHONE, CapabilityClient.FILTER_REACHABLE).await().nodes
            val nearest = phones.firstOrNull { it.isNearby } ?: phones.firstOrNull()
            if (nearest == null) phone.value = Phone.Away else Wearable.getMessageClient(app).sendMessage(nearest.id, path, data).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            phone.value = Phone.Away
        }
    }
}
