package com.geostamp.camera.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import com.geostamp.camera.photon.GeoStamp
import com.geostamp.camera.photon.GeoStampActivity
import com.hinnka.mycamera.MainActivity
import com.hinnka.mycamera.R
import com.geostamp.camera.data.StampSettings

class GeoStampAppWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val settings = StampSettings(context.applicationContext)
        val siteName = settings.siteName.trim()

        val siteStatus = if (siteName.isNotEmpty()) {
            "📍 Site: $siteName"
        } else {
            "📍 Ready to stamp"
        }

        for (appWidgetId in appWidgetIds) {
            val views = RemoteViews(context.packageName, R.layout.widget_geostamp)
            views.setTextViewText(R.id.widget_site_status, siteStatus)

            val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }

            // Camera: PhotonCamera's main screen. Reports: the GeoStamp photo list.
            val cameraIntent = Intent(context, MainActivity::class.java).apply {
                setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val cameraPendingIntent = PendingIntent.getActivity(context, 101, cameraIntent, pendingIntentFlags)
            views.setOnClickPendingIntent(R.id.widget_btn_camera, cameraPendingIntent)
            views.setOnClickPendingIntent(R.id.widget_root, cameraPendingIntent)

            // Punch: opens the camera in attendance mode (selfie camera, attendance stamp).
            val punchIntent = Intent(context, MainActivity::class.java).apply {
                action = GeoStamp.ACTION_PUNCH_IN
                setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val punchPendingIntent = PendingIntent.getActivity(context, 102, punchIntent, pendingIntentFlags)
            views.setOnClickPendingIntent(R.id.widget_btn_punch, punchPendingIntent)

            val galleryIntent = GeoStampActivity.intent(context, GeoStampActivity.Screen.GALLERY)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val galleryPendingIntent = PendingIntent.getActivity(context, 103, galleryIntent, pendingIntentFlags)
            views.setOnClickPendingIntent(R.id.widget_btn_gallery, galleryPendingIntent)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }

    companion object {
        fun updateAllWidgets(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val thisWidget = ComponentName(context, GeoStampAppWidgetProvider::class.java)
            val allWidgetIds = appWidgetManager.getAppWidgetIds(thisWidget)
            if (allWidgetIds != null && allWidgetIds.isNotEmpty()) {
                val intent = Intent(context, GeoStampAppWidgetProvider::class.java).apply {
                    action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, allWidgetIds)
                }
                context.sendBroadcast(intent)
            }
        }
    }
}
