package com.example.alarmbus

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import kotlin.math.roundToInt

/**
 * Gerenciador singleton para reprodução do som do alarme, vibração, controle de volume,
 * pausar música de fundo (Spotify/YouTube) e roteamento inteligente (Fone Bluetooth vs Alto-falante).
 */
object AlarmPlayer {
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var previousVolume: Int = -1
    private var activeStreamType: Int = AudioManager.STREAM_ALARM
    private var ringing: Boolean = false
    private var audioFocusRequest: AudioFocusRequest? = null

    fun isRinging(): Boolean = ringing

    fun forceResetRingingState() {
        ringing = false
    }

    private fun isBluetoothConnected(audioManager: AudioManager): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { device ->
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothA2dpOn || audioManager.isBluetoothScoOn
        }
    }

    private fun requestAudioFocus(audioManager: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                audioFocusRequest = focusRequest
                audioManager.requestAudioFocus(focusRequest)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_ALARM,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao solicitar AudioFocus", e)
        }
    }

    private fun abandonAudioFocus(audioManager: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao liberar AudioFocus", e)
        }
    }

    fun startAlarm(
        context: Context,
        ringtoneUri: Uri? = null,
        vibrate: Boolean = true,
        volumeLevelPercent: Float = 100f
    ) {
        if (ringing) return
        ringing = true

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        // 1. Pausa qualquer música ou áudio em segundo plano (Spotify, YouTube, Podcasts)
        requestAudioFocus(audioManager)

        val hasBluetooth = isBluetoothConnected(audioManager)

        // Se houver fone Bluetooth conectado, o som sai EXCLUSIVAMENTE pelo fone (STREAM_MUSIC / USAGE_MEDIA)
        // Caso contrário, sai pelo alto-falante do celular (STREAM_ALARM / USAGE_ALARM)
        activeStreamType = if (hasBluetooth) AudioManager.STREAM_MUSIC else AudioManager.STREAM_ALARM
        val audioUsage = if (hasBluetooth) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_ALARM
        val contentType = if (hasBluetooth) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SONIFICATION

        // 2. Salva o volume original do fluxo ativo do dispositivo
        val maxVol = audioManager.getStreamMaxVolume(activeStreamType)
        previousVolume = audioManager.getStreamVolume(activeStreamType)

        // 3. Ajusta o volume com base na porcentagem selecionada na barra (0 a 100%)
        val targetVol = (maxVol * (volumeLevelPercent / 100f)).roundToInt().coerceIn(0, maxVol)

        try {
            audioManager.setStreamVolume(activeStreamType, targetVol, 0)
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao ajustar volume", e)
        }

        // 4. Toca o som em loop usando MediaPlayer direcionado ao canal ativo
        try {
            val soundUri = ringtoneUri
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: Settings.System.DEFAULT_ALARM_ALERT_URI

            val player = MediaPlayer()
            player.setDataSource(context, soundUri)
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(audioUsage)
                    .setContentType(contentType)
                    .build()
            )
            player.isLooping = true
            player.prepare()
            player.start()
            mediaPlayer = player
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao tocar som do alarme", e)
        }

        // 5. Vibração
        if (vibrate) {
            try {
                val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vibratorManager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vibratorManager.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                }
                vibrator = vib

                if (vib.hasVibrator()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 500, 200, 500), 0))
                    } else {
                        @Suppress("DEPRECATION")
                        vib.vibrate(longArrayOf(0, 500, 200, 500), 0)
                    }
                }
            } catch (e: Exception) {
                Log.e("AlarmPlayer", "Erro ao acionar vibração", e)
            }
        }

        // 6. Abre a tela cheia de alarme (AlarmActivity) com o botão único gigante de desativação
        try {
            val alarmActivityIntent = Intent(context, AlarmActivity::class.java)
            alarmActivityIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            context.startActivity(alarmActivityIntent)
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao abrir AlarmActivity", e)
        }
    }

    fun stopAlarm(context: Context) {
        ringing = false

        // Zera o destino e desativa o alarme nas preferências salvas
        AlarmPreferences.saveAlarmConfig(
            context = context,
            lat = 0.0,
            lng = 0.0,
            address = "",
            dist = AlarmPreferences.getAlertDist(context),
            vibration = AlarmPreferences.isVibrationActive(context),
            volLevel = AlarmPreferences.getVolumeLevel(context),
            toneUri = AlarmPreferences.getToneUri(context),
            active = false
        )

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // 1. Cancela imediatamente todas as notificações de alarme e rastreamento da barra do Android
        try {
            notificationManager.cancel(LocationForegroundService.NOTIFICATION_ID)
            notificationManager.cancelAll()
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao cancelar notificação", e)
        }

        // 2. Para o serviço de monitoramento em segundo plano para limpar a memória
        try {
            val serviceIntent = Intent(context, LocationForegroundService::class.java)
            context.stopService(serviceIntent)
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao parar location service", e)
        }

        // 3. Para a mídia
        try {
            val player = mediaPlayer
            if (player != null) {
                if (player.isPlaying) {
                    player.stop()
                }
                player.release()
            }
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao parar mídia", e)
        } finally {
            mediaPlayer = null
        }

        // 4. Para a vibração
        try {
            vibrator?.cancel()
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao cancelar vibração", e)
        } finally {
            vibrator = null
        }

        // 5. Restaura o volume original do fluxo ativo que estava configurado no dispositivo antes do alarme
        if (previousVolume != -1) {
            try {
                audioManager.setStreamVolume(activeStreamType, previousVolume, 0)
            } catch (e: Exception) {
                Log.e("AlarmPlayer", "Erro ao restaurar volume original", e)
            } finally {
                previousVolume = -1
            }
        }

        // 6. Libera o foco do áudio para a música (Spotify/YouTube) voltar a tocar automaticamente
        abandonAudioFocus(audioManager)

        // 7. Para o serviço de sobreposição (Overlay) caso ativo
        try {
            val overlayIntent = Intent(context, AlarmOverlayService::class.java)
            context.stopService(overlayIntent)
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao parar overlay service", e)
        }

        // 8. Envia o Broadcast com instrução de ZERAR TUDO na MainActivity
        try {
            val updateIntent = Intent("com.example.alarmbus.ACTION_ALARM_STOPPED").apply {
                setPackage(context.packageName)
            }
            context.sendBroadcast(updateIntent)
        } catch (e: Exception) {
            Log.e("AlarmPlayer", "Erro ao enviar broadcast stop", e)
        }
    }
}
