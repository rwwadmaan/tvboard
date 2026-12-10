package jo.rwwadmaan.tvboard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** تشغيل التطبيق عند إقلاع الجهاز (قد تمنعه بعض الأجهزة؛ انظر README). */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            Intent i = new Intent(ctx, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        }
    }
}
