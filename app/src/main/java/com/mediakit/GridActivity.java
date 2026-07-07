package com.mediakit;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 多宫格解码页：1/4/9 宫格可选，每格独立调用 so（H264PlayApi）解码显示，
 * 读取 assets 的 .dat 裸流循环解码。每格可单独点按开/停，顶栏可全开/全停。
 *
 * 每格 = SurfaceView（渲染） + 覆盖层状态文字 + 独立 {@link GridDecodeCell}。
 */
public class GridActivity extends Activity {
    private static final String TAG = "GridActivity";
    // 宫格数与行列（rows x cols）——含非完全平方数 6/12
    private static final int[] GRID_COUNT = {1, 4, 6, 9, 12, 16};
    private static final int[] GRID_ROWS  = {1, 2, 2, 3, 3, 4};
    private static final int[] GRID_COLS  = {1, 2, 3, 3, 4, 4};
    private static final int[] FPS_INTERVAL_US = {16666, 14286, 12500, 11111, 33333, 20000};

    private GridLayout mGrid;
    private final List<GridDecodeCell> mCells = new ArrayList<>();
    private final List<TextView> mStatus = new ArrayList<>();

    private Spinner spGrid, spCodec, spSize, spFps;
    private final Handler mHandler = new Handler();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_grid);

        mGrid = findViewById(R.id.grid);
        spGrid  = findViewById(R.id.sp_grid);
        spCodec = findViewById(R.id.sp_codec);
        spSize  = findViewById(R.id.sp_size);
        spFps   = findViewById(R.id.sp_fps);
        spGrid.setAdapter(adapter("1宫格", "4宫格", "6宫格", "9宫格", "12宫格", "16宫格"));
        spCodec.setAdapter(adapter("H.264", "H.265"));
        spSize.setAdapter(adapter("1080P", "720P", "4K"));
        spFps.setAdapter(adapter("60FPS", "70FPS", "80FPS", "90FPS", "30FPS", "50FPS"));

        spGrid.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> p, View v, int pos, long id) {
                buildGrid(pos);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> p) {}
        });

        findViewById(R.id.btn_start_all).setOnClickListener(v -> startAll());
        findViewById(R.id.btn_stop_all).setOnClickListener(v -> stopAll());

        buildGrid(0);   // 默认 1 宫格
        mHandler.postDelayed(mRefresh, 1000);
    }

    /** 按下拉项(rows x cols)重建宫格。 */
    private void buildGrid(int gridPos) {
        stopAll();
        mGrid.removeAllViews();
        mCells.clear();
        mStatus.clear();

        int rows = GRID_ROWS[gridPos];
        int cols = GRID_COLS[gridPos];
        int count = GRID_COUNT[gridPos];
        mGrid.setColumnCount(cols);
        mGrid.setRowCount(rows);

        // 容器尺寸就绪后再按格分配宽高
        mGrid.post(() -> {
            int cellW = mGrid.getWidth() / cols;
            int cellH = mGrid.getHeight() / rows;
            for (int i = 0; i < count; i++) {
                addCell(i, cellW, cellH, rows, cols);
            }
        });
    }

    private void addCell(int index, int cellW, int cellH, int rows, int cols) {
        FrameLayout frame = new FrameLayout(this);
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
        lp.width = cellW;
        lp.height = cellH;
        lp.rowSpec = GridLayout.spec(index / cols);
        lp.columnSpec = GridLayout.spec(index % cols);
        lp.setMargins(2, 2, 2, 2);
        frame.setLayoutParams(lp);

        SurfaceView sv = new SurfaceView(this);
        sv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        frame.addView(sv);

        TextView status = new TextView(this);
        status.setText("空闲");
        status.setTextColor(0xFFFFFFFF);
        status.setBackgroundColor(0x80000000);
        status.setTextSize(10);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.gravity = Gravity.TOP | Gravity.START;
        status.setLayoutParams(slp);
        frame.addView(status);

        // 触摸该宫格窗口即开始/停止解码（SurfaceView/TextView 默认不消费点击，事件落到 frame）
        final int idx = index;
        frame.setOnClickListener(v -> toggleCell(idx));

        mGrid.addView(frame);

        GridDecodeCell cell = new GridDecodeCell(index, sv);
        mCells.add(cell);
        mStatus.add(status);
    }

    private void toggleCell(int index) {
        GridDecodeCell cell = mCells.get(index);
        if (cell.isRunning()) {
            cell.stop();
            mStatus.get(index).setText("空闲");
        } else {
            startCell(cell, index);
        }
    }

    private void startCell(GridDecodeCell cell, int index) {
        boolean isHevc = spCodec.getSelectedItemPosition() == 1;
        int sizeIdx = spSize.getSelectedItemPosition();
        int w = sizeIdx == 1 ? 1280 : sizeIdx == 2 ? 3840 : 1920;
        int h = sizeIdx == 1 ? 720  : sizeIdx == 2 ? 2160 : 1080;
        int interval = FPS_INTERVAL_US[spFps.getSelectedItemPosition()];
        byte[] data = loadAsset(getVideoName(isHevc, sizeIdx));
        if (data == null) { mStatus.get(index).setText("加载失败"); return; }
        cell.start(data, isHevc, w, h, interval);
        mStatus.get(index).setText("解码中");
    }

    private void startAll() {
        for (int i = 0; i < mCells.size(); i++) {
            if (!mCells.get(i).isRunning()) startCell(mCells.get(i), i);
        }
    }

    private void stopAll() {
        for (int i = 0; i < mCells.size(); i++) {
            mCells.get(i).stop();
            if (i < mStatus.size()) mStatus.get(i).setText("空闲");
        }
    }

    // 每秒刷新每格帧率/分辨率
    private final Runnable mRefresh = new Runnable() {
        @Override public void run() {
            for (int i = 0; i < mCells.size(); i++) {
                GridDecodeCell cell = mCells.get(i);
                if (cell.isRunning()) {
                    int fps = cell.getFrameNum();
                    int[] res = cell.getResolution();
                    mStatus.get(i).setText(fps + "fps " + res[0] + "x" + res[1]);
                }
            }
            mHandler.postDelayed(this, 1000);
        }
    };

    private String getVideoName(boolean isHevc, int sizeIdx) {
        String c = isHevc ? "h265" : "h264";
        String s = sizeIdx == 0 ? "1080P" : sizeIdx == 1 ? "720P" : "4K";
        return c + "_" + s + ".dat";
    }

    private byte[] loadAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) out.write(tmp, 0, n);
            return out.toByteArray();
        } catch (Exception e) {
            Log.e(TAG, "loadAsset failed: " + name, e);
            return null;
        }
    }

    private ArrayAdapter<String> adapter(String... items) {
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return a;
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopAll();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mHandler.removeCallbacks(mRefresh);
        stopAll();
    }
}
