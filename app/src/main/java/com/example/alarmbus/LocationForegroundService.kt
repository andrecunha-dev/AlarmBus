package com.example.alarmbus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

/**
 * Serviço em primeiro plano responsável por monitorar a localização exata do GPS em tempo real,
 * manter a CPU ativa com WakeLock para evitar travamentos pelo Modo Doze e acionar o alarme ao entrar no raio.
 */
class LocationForegroundService : Service() {

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_LOCATION_ID = "location_channel"
        const val CHANNEL_ALARM_ID = "alarm_channel"
        var isServiceRunning = false
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannels()

        // Chama startForeground imediatamente em 1ms no onCreate() para garantir a aprovação do Android
        try {
            val notification = createTrackingNotification("Monitorando sua localização...")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e("LocationService", "Erro no startForeground onCreate: ${e.message}")
        }

        // Adquire WakeLock parcial para impedir que o Android congele o GPS no bolso (Modo Doze)
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AlarmBus::GPSWakeLock").apply {
                acquire(120 * 60 * 1000L) // Mantém CPU acordada por até 2 horas
            }
        } catch (e: Exception) {
            Log.e("LocationService", "Erro ao adquirir WakeLock", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            val destLat = intent.getDoubleExtra("destLat", 0.0)
            val destLng = intent.getDoubleExtra("destLng", 0.0)
            val alertDist = intent.getIntExtra("alertDist", 0)

            if (intent.hasExtra("active") && !intent.getBooleanExtra("active", true)) {
                if (::locationCallback.isInitialized) {
                    try {
                        fusedLocationClient.removeLocationUpdates(locationCallback)
                    } catch (e: Exception) {
                    }
                }
                if (::notificationManager.isInitialized) {
                    notificationManager.cancel(NOTIFICATION_ID)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                stopSelf()
                return START_NOT_STICKY
            }

            if (destLat != 0.0 && destLng != 0.0) {
                AlarmPreferences.saveAlarmConfig(
                    context = this,
                    lat = destLat,
                    lng = destLng,
                    address = AlarmPreferences.getDestAddress(this),
                    dist = if (alertDist > 0) alertDist else AlarmPreferences.getAlertDist(this),
                    vibration = AlarmPreferences.isVibrationActive(this),
                    volLevel = AlarmPreferences.getVolumeLevel(this),
                    toneUri = AlarmPreferences.getToneUri(this),
                    active = true
                )
            }
        }

        val active = AlarmPreferences.isAlarmActive(this)
        val destLat = AlarmPreferences.getDestLat(this)
        val destLng = AlarmPreferences.getDestLng(this)

        if (!active || destLat == 0.0 || destLng == 0.0) {
            if (::locationCallback.isInitialized) {
                try {
                    fusedLocationClient.removeLocationUpdates(locationCallback)
                } catch (e: Exception) {
                }
            }
            if (::notificationManager.isInitialized) {
                notificationManager.cancel(NOTIFICATION_ID)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = createTrackingNotification("Monitorando sua localização...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        startLocationTracking()

        return START_STICKY
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val locationChannel = NotificationChannel(
                CHANNEL_LOCATION_ID,
                "Monitoramento de Localização",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notificação de acompanhamento da distância até o destino"
            }

            val alarmChannel = NotificationChannel(
                CHANNEL_ALARM_ID,
                "Alerta de Chegada",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notificação disparada ao chegar perto do destino"
                setSound(null, null)
                enableVibration(true)
            }

            notificationManager.createNotificationChannel(locationChannel)
            notificationManager.createNotificationChannel(alarmChannel)
        }
    }

    private fun createTrackingNotification(statusText: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_LOCATION_ID)
            .setContentTitle("AlarmBus GPS")
            .setContentText(statusText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun showAlarmTriggeredNotification(distanciaMetros: Int) {
        val alarmIntent = Intent(this, AlarmActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this,
            2,
            alarmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, AlarmActionReceiver::class.java).apply {
            action = "PARAR_ALARME"
        }
        val stopPendingIntent = PendingIntent.getBroadcast(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ALARM_ID)
            .setContentTitle("🚨 VOCÊ ESTÁ CHEGANDO!")
            .setContentText("Destino a aproximadamente ${distanciaMetros}m. Prepare-se para descer.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(fullScreenPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .addAction(R.drawable.ic_launcher_foreground, "DESATIVAR ALARME", stopPendingIntent)
            .setAutoCancel(false)
            .setOngoing(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun startLocationTracking() {
        if (::locationCallback.isInitialized) {
            try {
                fusedLocationClient.removeLocationUpdates(locationCallback)
            } catch (e: Exception) {
            }
        }

        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 3000L)
            .setMinUpdateIntervalMillis(2000L)
            .setMinUpdateDistanceMeters(0f)
            .setGranularity(Granularity.GRANULARITY_FINE)
            .setWaitForAccurateLocation(false)
            .build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                val location = locationResult.lastLocation ?: return
                if (ItineraryManager.isRecording(this@LocationForegroundService)) {
                    ItineraryManager.addLiveWaypoint(this@LocationForegroundService, location.latitude, location.longitude)
                }
                verificarProximidade(location)
            }
        }

        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            // Executa verificação instantânea na ativação com a última posição conhecida do GPS
            try {
                fusedLocationClient.lastLocation.addOnSuccessListener { lastLoc ->
                    if (lastLoc != null && AlarmPreferences.isAlarmActive(this)) {
                        verificarProximidade(lastLoc)
                    }
                }
            } catch (e: Exception) {
            }

            fusedLocationClient.requestLocationUpdates(
                locationRequest,
                locationCallback,
                Looper.getMainLooper()
            )
        }
    }

    private fun verificarProximidade(location: Location) {
        val destLat = AlarmPreferences.getDestLat(this)
        val destLng = AlarmPreferences.getDestLng(this)
        val alertDist = AlarmPreferences.getAlertDist(this)
        val active = AlarmPreferences.isAlarmActive(this)

        if (destLat == 0.0 || destLng == 0.0 || !active) {
            if (::locationCallback.isInitialized) {
                fusedLocationClient.removeLocationUpdates(locationCallback)
            }
            return
        }

        val destino = Location("").apply {
            latitude = destLat
            longitude = destLng
        }

        val realDistance = location.distanceTo(destino)

        processarDistanciaEAlarme(location, realDistance, alertDist)
    }

    private fun processarDistanciaEAlarme(location: Location, realDistance: Float, alertDist: Int) {
        if (!AlarmPreferences.isAlarmActive(this)) {
            if (::locationCallback.isInitialized) {
                fusedLocationClient.removeLocationUpdates(locationCallback)
            }
            return
        }

        // Envia broadcast para a MainActivity atualizar a interface com a distância exata e idêntica do mapa
        val updateIntent = Intent("LOCATION_UPDATE").apply {
            putExtra("latitude", location.latitude)
            putExtra("longitude", location.longitude)
            putExtra("distancia", realDistance.toDouble())
            setPackage(packageName)
        }
        sendBroadcast(updateIntent)

        if (AlarmPlayer.isRinging()) {
            showAlarmTriggeredNotification(realDistance.toInt())
        } else {
            val status = "Destino a ${realDistance.toInt()} m"
            val notification = createTrackingNotification(status)
            notificationManager.notify(NOTIFICATION_ID, notification)

            // Dispara o alarme exatamente quando a distância do GPS entrar no raio configurado (ex: <= 300m)
            if (realDistance <= alertDist && AlarmPreferences.isAlarmActive(this)) {
                val toneUri = AlarmPreferences.getToneUri(this)
                val vibrate = AlarmPreferences.isVibrationActive(this)
                val volLevel = AlarmPreferences.getVolumeLevel(this)

                AlarmPlayer.startAlarm(
                    context = this,
                    ringtoneUri = toneUri,
                    vibrate = vibrate,
                    volumeLevelPercent = volLevel
                )
                showAlarmTriggeredNotification(realDistance.toInt())
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceRunning = false
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            Log.e("LocationService", "Erro ao liberar WakeLock", e)
        }
        if (::locationCallback.isInitialized) {
            fusedLocationClient.removeLocationUpdates(locationCallback)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        if (::notificationManager.isInitialized) {
            notificationManager.cancel(NOTIFICATION_ID)
            notificationManager.cancelAll()
        }
    }
}
