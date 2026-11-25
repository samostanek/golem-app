package app.golem.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.golem.MainActivity
import app.golem.R
import app.golem.core.ModuleError
import app.golem.core.ShotRow
import app.golem.core.ShotStatus
import java.util.Locale

/** Notification channels and the notifications the app posts. */
object Notifier {
    const val CH_SESSION = "session"
    const val CH_SHOTS = "shots"
    const val CH_ERRORS = "errors"
    const val CH_WATCH = "watch"
    const val WATCH_ID = 1

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(CH_SESSION, "Session started", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Someone opened a session on GOLEM"
                },
                NotificationChannel(CH_SHOTS, "New shots", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Every published discharge"
                },
                NotificationChannel(CH_ERRORS, "Module errors", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A module failed in the latest discharge (rules chosen in Settings)"
                },
                NotificationChannel(CH_WATCH, "Watching a session", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while the app watches an open session in the background"
                },
            ),
        )
    }

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun open(context: Context, uri: Uri, request: Int): PendingIntent = PendingIntent.getActivity(
        context, request,
        Intent(Intent.ACTION_VIEW, uri, context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun post(context: Context, id: Int, n: Notification) {
        if (!canPost(context)) return
        try {
            NotificationManagerCompat.from(context).notify(id, n)
        } catch (e: SecurityException) {
            // permission revoked meanwhile
        }
    }

    fun sessionStarted(context: Context, session: Int?, setup: String?) {
        post(
            context, 100_000 + (session ?: 0),
            NotificationCompat.Builder(context, CH_SESSION)
                .setSmallIcon(R.drawable.ic_stat_golem)
                .setContentTitle("GOLEM session ${session ?: ""} started".replace("  ", " "))
                .setContentText(setup ?: "Tap to watch it live")
                .setContentIntent(open(context, MainActivity.liveUri(), 1))
                .setAutoCancel(true)
                .build(),
        )
    }

    fun newShot(context: Context, row: ShotRow?, n: Int, missed: Int) {
        val status = row?.status?.let { label(it) }
        val values = listOfNotNull(
            row?.ipMaxKA?.let { String.format(Locale.getDefault(), "Ip %.2f kA", it) },
            row?.durationMs?.let { String.format(Locale.getDefault(), "%.1f ms", it) },
        ).joinToString(" · ")
        post(
            context, 200_000 + n % 100_000,
            NotificationCompat.Builder(context, CH_SHOTS)
                .setSmallIcon(R.drawable.ic_stat_golem)
                .setContentTitle("#$n" + (status?.let { " · $it" } ?: "") + if (missed > 0) " (+$missed more)" else "")
                .setContentText(listOfNotNull(values.ifEmpty { null }, row?.comment).joinToString(" · ").ifEmpty { "New discharge published" })
                .setStyle(NotificationCompat.BigTextStyle().bigText(listOfNotNull(values.ifEmpty { null }, row?.comment).joinToString("\n")))
                .setContentIntent(open(context, MainActivity.shotUri(n), 2))
                .setAutoCancel(true)
                .build(),
        )
    }

    fun moduleErrors(context: Context, n: Int, errors: List<ModuleError>) {
        if (errors.isEmpty()) return
        val lines = errors.map { "${it.moduleName}: ${it.detail}" }
        post(
            context, 300_000 + n % 100_000,
            NotificationCompat.Builder(context, CH_ERRORS)
                .setSmallIcon(R.drawable.ic_stat_golem)
                .setContentTitle("#$n: " + if (errors.size == 1) "${errors[0].moduleName} failed" else "${errors.map { it.moduleId }.distinct().size} modules with errors")
                .setContentText(lines.first())
                .setStyle(NotificationCompat.BigTextStyle().bigText(lines.joinToString("\n")))
                .setContentIntent(open(context, MainActivity.shotUri(n), 3))
                .setAutoCancel(true)
                .build(),
        )
    }

    /** The ongoing notification of [LiveWatchService]. */
    fun watching(context: Context, text: String, stop: PendingIntent): Notification =
        NotificationCompat.Builder(context, CH_WATCH)
            .setSmallIcon(R.drawable.ic_stat_golem)
            .setContentTitle("Watching GOLEM")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open(context, MainActivity.liveUri(), 4))
            .addAction(0, "Stop watching", stop)
            .build()

    fun test(context: Context) = post(
        context, 999,
        NotificationCompat.Builder(context, CH_SHOTS)
            .setSmallIcon(R.drawable.ic_stat_golem)
            .setContentTitle("GOLEM notifications work")
            .setContentText("You'll be told about sessions, shots and module errors as set in Settings.")
            .setAutoCancel(true)
            .build(),
    )

    private fun label(s: ShotStatus) = when (s) {
        ShotStatus.PLASMA -> "plasma"
        ShotStatus.NO_PLASMA -> "no plasma"
        ShotStatus.ABORTED -> "aborted"
        ShotStatus.ANALYSING -> "analysing"
        ShotStatus.NO_ANALYSIS -> "no analysis"
    }
}
