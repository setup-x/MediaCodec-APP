package com.mediakit;

import android.app.Activity;
import android.os.Bundle;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.TextView;

/**
 * 解码测试主界面：顶部参数栏 + 全屏视频层 + 底部结果区。
 * 选择编码/分辨率/帧率/渲染目标/同步模式/时长后点击按钮开始测试，
 * 结束后展示平均延时、标准差、极值。
 */
public class MainActivity extends Activity implements TaskController.Callback {
    private static final int[] DURATION_SEC = {0, 10, 30, 60};   // 与下拉项一一对应

    private TaskController mController;
    private TextView mResult;
    private Button mButton;
    private long mStart;
    private String mFpsLabel = "60FPS";   // 当前选中帧率，用于结果区文案

    private SurfaceView mSurfaceView;
    private TextureView mTextureView;
    private DecoderGLSurfaceView mGlView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        applyImmersiveFullscreen();

        mResult = findViewById(R.id.result);
        mButton = findViewById(R.id.btn_test);
        mSurfaceView = findViewById(R.id.surface);
        mTextureView = findViewById(R.id.texture);
        mGlView = findViewById(R.id.gl_surface);

        Spinner spCodec = findViewById(R.id.sp_codec);
        Spinner spSize  = findViewById(R.id.sp_size);
        Spinner spFps   = findViewById(R.id.sp_fps);
        Spinner spView  = findViewById(R.id.sp_view);
        Spinner spSync  = findViewById(R.id.sp_sync);
        Spinner spDur   = findViewById(R.id.sp_duration);
        Spinner spMode  = findViewById(R.id.sp_mode);
        spCodec.setAdapter(adapter("H.264", "H.265"));
        spSize.setAdapter(adapter("1080P", "720P", "4K"));
        spFps.setAdapter(adapter("60FPS", "70FPS", "80FPS", "90FPS", "30FPS", "50FPS"));
        spView.setAdapter(adapter("SurfaceView", "TextureView", "GLSurfaceView"));
        spSync.setAdapter(adapter("不要同步", "即时同步", "延迟同步"));
        spDur.setAdapter(adapter("手动停止", "10秒", "30秒", "60秒"));
        spMode.setAdapter(adapter("文件(SO)", "实时流"));

        mController = new TaskController(this, this);
        mSurfaceView.getHolder().addCallback(mController);
        mTextureView.setSurfaceTextureListener(mController);
        mGlView.setOnSurfaceReady(mController);
        ((DriverView) findViewById(R.id.driver)).notifyCallback = mController;

        spView.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View v, int pos, long id) {
                switchViewType(pos);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) {}
        });
        switchViewType(0);

        mButton.setOnClickListener(v -> {
            mController.setCodec(spCodec.getSelectedItemPosition());
            mController.setSize(spSize.getSelectedItemPosition());
            mController.setFps(spFps.getSelectedItemPosition());
            mController.setSyncOption(spSync.getSelectedItemPosition());
            mController.setDuration(DURATION_SEC[spDur.getSelectedItemPosition()]);
            mController.setTestMode(spMode.getSelectedItemPosition());
            mFpsLabel = (String) spFps.getSelectedItem();   // 记录帧率文案供结果区显示
            if (mController.isRunning()) mController.stopTask();
            else mController.startTask();
        });

        findViewById(R.id.btn_grid).setOnClickListener(v ->
                startActivity(new android.content.Intent(this, GridActivity.class)));
    }

    private void switchViewType(int pos) {
        mController.setViewType(pos);
        mSurfaceView.setVisibility(pos == 0 ? View.VISIBLE : View.GONE);
        mTextureView.setVisibility(pos == 1 ? View.VISIBLE : View.GONE);
        mGlView.setVisibility(pos == 2 ? View.VISIBLE : View.GONE);
    }

    private ArrayAdapter<String> adapter(String... items) {
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return a;
    }

    @Override public void onTaskStarted() {
        mStart = System.currentTimeMillis();
        runOnUiThread(() -> { mButton.setText("停止"); mResult.setText("测试中…"); });
    }

    @Override public void onTaskStopped(Result r) {
        long sec = (System.currentTimeMillis() - mStart) / 1000;
        runOnUiThread(() -> {
            mButton.setText("开始测试");
            StringBuilder sb = new StringBuilder();
            sb.append("测试时长：").append(sec).append(" 秒\n\n");
            // native cost 单位为 μs，÷1000 换算 ms
            sb.append(mFpsLabel).append(" 解码平均延时：").append(r.average / 1000.0f).append(" ms\n");
            sb.append("波动标准差：").append(r.deviation / 1000.0f).append(" ms\n");
            sb.append("最大延时：").append(r.max / 1000.0f).append(" ms\n");
            sb.append("最小延时：").append(r.min / 1000.0f).append(" ms\n");
            mResult.setText(sb.toString());
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        mController.stopTask();
        mGlView.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mGlView.onResume();
    }

    /** 沉浸式全屏：隐藏状态栏 + 导航栏，铺满整个屏幕。 */
    private void applyImmersiveFullscreen() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveFullscreen();
    }
}
