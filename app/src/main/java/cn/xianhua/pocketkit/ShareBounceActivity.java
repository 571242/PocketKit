package cn.xianhua.pocketkit;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import cn.xianhua.pocketkit.automation.JumpReturnController;

/**
 * 默认禁用的极简系统分享替身入口：按所选延迟关闭并返回源 App，不读取也不保存任何分享内容。
 */
public final class ShareBounceActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable finishTask = () -> {
        if (!isFinishing()) finish();
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int delay = Math.max(500, Math.min(800, JumpReturnController.getDelayMs(this)));
        JumpReturnController.vibrateShort(this);
        Toast.makeText(this, "已秒回", Toast.LENGTH_SHORT).show();
        main.postDelayed(finishTask, delay);
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
