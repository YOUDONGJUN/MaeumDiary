package com.maeum.diary;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** 앱에서 나간 뒤 시스템이 실행하는 자동 백업입니다. */
public class AutoBackupJob extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            String result = new AutoBackup(this).run(false);
            jobFinished(params, AutoBackup.FAILED.equals(result)); // 실패하면 간격을 늘려 가며 다시 시도합니다.
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
