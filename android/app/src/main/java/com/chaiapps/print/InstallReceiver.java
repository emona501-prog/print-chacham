package com.chaiapps.print;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/** מקבל את תוצאת התקנת העדכון ממערכת אנדרואיד. */
public class InstallReceiver extends BroadcastReceiver {
    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context c, Intent i) {
        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm == null) { Updater.report("ההתקנה נכשלה"); return; }
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                c.startActivity(confirm);
                Updater.report("אשר את ההתקנה בחלון שנפתח");
            } catch (Exception e) {
                Updater.report("לא ניתן לפתוח את חלון ההתקנה");
            }
        } else if (st == PackageInstaller.STATUS_SUCCESS) {
            Updater.report("העדכון הותקן");
        } else if (st == PackageInstaller.STATUS_FAILURE_ABORTED) {
            Updater.report("ההתקנה בוטלה");
        } else {
            Updater.report("ההתקנה נכשלה. נסה שוב");
        }
    }
}
