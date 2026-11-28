package com.github.tvbox.osc.player.danmu;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkUtils;
import com.lzy.okgo.OkGo;

import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import master.flame.danmaku.controller.DrawHandler;
import master.flame.danmaku.danmaku.model.BaseDanmaku;
import master.flame.danmaku.danmaku.model.DanmakuTimer;
import master.flame.danmaku.danmaku.model.IDisplayer;
import master.flame.danmaku.danmaku.model.android.DanmakuContext;
import master.flame.danmaku.ui.widget.DanmakuView;
import okhttp3.Call;
import okhttp3.Response;
import okhttp3.ResponseBody;
import xyz.doikki.videoplayer.player.VideoView;

/** Owns one playback host's danmaku state on the main thread. */
public final class DanmuSessionController {
    private static final String TAG = "DanmuSessionController";

    private final FrameLayout container;
    private final MyVideoView videoView;
    private final DanmuHost host;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final ExecutorService releaser = Executors.newSingleThreadExecutor();

    private Episode episode;
    private String progressKey;
    private String subtitleKey;
    private String source;
    private boolean enabled = HawkUtils.getDanmuOpen();
    private boolean inPip;
    private boolean disposed;
    private boolean reloadPending;
    private boolean loadFailed;

    private Load load;
    private Parser pendingParser;
    private Renderer renderer;
    private boolean retiring;

    public DanmuSessionController(FrameLayout container, MyVideoView videoView, DanmuHost host) {
        this.container = container;
        this.videoView = videoView;
        this.host = host;
        videoView.setDanmuSession(this);
    }

    public void selectEpisode(String sourceKey, String vodId, String flag, int index, String url) {
        progressKey = null;
        subtitleKey = null;
        if (episode != null && episode.matches(sourceKey, vodId, flag, index, url)) return;
        episode = new Episode(sourceKey, vodId, flag, index, url);
        setSource(null);
    }

    public void expectPlayResult(String progressKey, String subtitleKey) {
        this.progressKey = progressKey;
        this.subtitleKey = subtitleKey;
    }

    public void acceptPlayResult(JSONObject result) {
        if (disposed || episode == null || progressKey == null
                || !Objects.equals(episode.url, result.optString("key", null))
                || !Objects.equals(progressKey, result.optString("proKey", null))
                || !Objects.equals(subtitleKey, result.optString("subtKey", null))) return;
        setSource(result.isNull("danmaku") ? null : result.optString("danmaku", null));
    }

    public void onSettingsChanged(boolean reload) {
        boolean open = HawkUtils.getDanmuOpen();
        if (enabled != open) loadFailed = false;
        enabled = open;
        reloadPending |= reload;
        if (renderer != null && renderer.ready && !reloadPending) applySettings(renderer.context);
        reconcile();
    }

    public void setPictureInPicture(boolean inPip) {
        this.inPip = inPip;
        reconcile();
    }

    public void onVideoStateChanged() {
        int state = videoView.getCurrentPlayState();
        if (state == VideoView.STATE_IDLE || state == VideoView.STATE_PREPARING
                || state == VideoView.STATE_ERROR || state == VideoView.STATE_PLAYBACK_COMPLETED) {
            onVideoReset();
        } else {
            syncClock(null);
        }
    }

    public void onVideoSeek(long position) {
        if (!isVideoRunning()) suspendClock(true);
        else syncClock(position);
    }

    public void onVideoReset() {
        suspendClock(true);
    }

    public void dispose() {
        disposed = true;
        videoView.setDanmuSession(null);
        cancelLoad();
        retireRenderer();
        loader.shutdownNow();
        releaser.shutdown();
    }

    private void setSource(String value) {
        String next = TextUtils.isEmpty(value) ? null : value;
        if (Objects.equals(next, source)) {
            // A new playback result may recover an earlier failure for this episode.
            if (loadFailed) {
                loadFailed = false;
                reconcile();
            }
            return;
        }
        source = next;
        host.setHasDanmu(source != null);
        reloadPending = false;
        loadFailed = false;
        cancelLoad();
        retireRenderer();
        reconcile();
    }

    private boolean canPrepare() {
        return !disposed && enabled && !inPip && source != null;
    }

    private void reconcile() {
        if (!canPrepare()) {
            suspendClock(true);
            cancelLoad();
            if (renderer != null && !renderer.ready) retireRenderer();
            return;
        }
        if (reloadPending) {
            reloadPending = false;
            loadFailed = false;
            cancelLoad();
            retireRenderer();
        }
        if (renderer != null) {
            syncClock(null);
        } else if (pendingParser != null) {
            if (!retiring) prepareRenderer();
        } else if (load == null && !loadFailed) {
            startLoad();
        }
    }

    private void startLoad() {
        String requestedSource = source;
        Load request = new Load();
        load = request;
        request.future = loader.submit(() -> {
            Parser parser = null;
            try {
                if (request.cancelled) return;
                String content = readContent(requestedSource, request);
                if (request.cancelled) return;
                if (!TextUtils.isEmpty(content)) parser = Parser.fromContent(content);
            } catch (IOException | RuntimeException e) {
                if (!request.cancelled) Log.w(TAG, "Unable to load danmaku", e);
            }
            if (request.cancelled) return;
            Parser result = parser;
            App.post(() -> onLoaded(request, result));
        });
    }

    private static String readContent(String source, Load request) throws IOException {
        if (source.startsWith("file")) return FileUtils.read(source);
        if (!source.startsWith("http")) return source;
        Call call = OkGo.<String>get(source).getRawCall();
        request.call = call;
        if (request.cancelled) {
            call.cancel();
            return null;
        }
        try (Response response = call.execute()) {
            ResponseBody body = response.body();
            return !request.cancelled && response.isSuccessful() && body != null ? body.string() : null;
        }
    }

    private void onLoaded(Load request, Parser parser) {
        if (request != load || !canPrepare()) return;
        load = null;
        pendingParser = parser;
        loadFailed = parser == null;
        reconcile();
    }

    private void cancelLoad() {
        pendingParser = null;
        if (load == null) return;
        Load request = load;
        load = null;
        request.cancelled = true;
        Call call = request.call;
        if (call != null) call.cancel();
        request.future.cancel(true);
    }

    private void prepareRenderer() {
        Parser parser = pendingParser;
        pendingParser = null;
        ClockView view = new ClockView(container.getContext());
        Renderer current = new Renderer(view);
        renderer = current;
        view.setVisibility(View.INVISIBLE);
        container.addView(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        applySettings(current.context);
        view.setCallback(new DrawHandler.Callback() {
            @Override
            public void prepared() {
                App.post(() -> onPrepared(current));
            }

            @Override public void updateTimer(DanmakuTimer timer) {}
            @Override public void danmakuShown(BaseDanmaku danmaku) {}
            @Override public void drawingFinished() {}
        });
        try {
            view.prepare(parser, current.context);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to prepare danmaku", e);
            loadFailed = true;
            retireRenderer();
        }
    }

    private void onPrepared(Renderer current) {
        if (renderer != current || !canPrepare()) return;
        current.ready = true;
        applySettings(current.context);
        syncClock(null);
    }

    private void retireRenderer() {
        if (renderer == null) return;
        Renderer old = renderer;
        renderer = null;
        retiring = true;
        old.view.setVisibility(View.INVISIBLE);
        container.removeView(old.view);
        // release() waits for the draw thread. Detach first so layout cannot race it.
        releaser.execute(() -> {
            try {
                old.view.release();
            } finally {
                App.post(() -> {
                    retiring = false;
                    if (!disposed) reconcile();
                });
            }
        });
    }

    private boolean isVideoRunning() {
        int state = videoView.getCurrentPlayState();
        return (state == VideoView.STATE_PLAYING || state == VideoView.STATE_BUFFERED)
                && videoView.isPlaybackAdvancing();
    }

    private void syncClock(Long seekPosition) {
        Renderer current = renderer;
        if (!canPrepare() || current == null || !current.ready) return;
        if (!isVideoRunning()) {
            suspendClock(false);
            return;
        }
        if (current.running && seekPosition == null) return;
        long position = seekPosition == null ? videoView.getCurrentPosition() : seekPosition;
        if (current.started) {
            current.view.seekTo(position);
        } else {
            current.view.start(position);
            current.started = true;
        }
        current.view.show();
        current.view.setVisibility(View.VISIBLE);
        current.running = true;
    }

    private void suspendClock(boolean hide) {
        Renderer current = renderer;
        if (current == null) return;
        if (hide && current.view.getVisibility() == View.VISIBLE) {
            // Let onDraw acknowledge any frame already requested by the draw thread.
            current.view.hide();
            current.view.clear();
        }
        if (current.running) {
            current.running = false;
            current.view.pause();
            // DFM's queued START/SEEK can remove a PAUSE placed behind it.
            current.view.afterDrawCommands(() -> {
                if (renderer == current && !current.running) current.view.pause();
            });
        }
    }

    private static void applySettings(DanmakuContext context) {
        int maxLine = HawkUtils.getDanmuMaxLine();
        HashMap<Integer, Integer> maxLines = new HashMap<>();
        maxLines.put(BaseDanmaku.TYPE_FIX_TOP, maxLine);
        maxLines.put(BaseDanmaku.TYPE_SCROLL_RL, maxLine);
        maxLines.put(BaseDanmaku.TYPE_SCROLL_LR, maxLine);
        maxLines.put(BaseDanmaku.TYPE_FIX_BOTTOM, maxLine);
        context.setMaximumLines(maxLines).setScrollSpeedFactor(HawkUtils.getDanmuSpeed())
                .setDanmakuTransparency(HawkUtils.getDanmuAlpha()).setScaleTextSize(HawkUtils.getDanmuSizeScale());
        context.setDanmakuStyle(IDisplayer.DANMAKU_STYLE_STROKEN, 3).setDanmakuMargin(8);
    }

    private static final class Episode {
        final String sourceKey;
        final String vodId;
        final String flag;
        final int index;
        final String url;

        Episode(String sourceKey, String vodId, String flag, int index, String url) {
            this.sourceKey = sourceKey;
            this.vodId = vodId;
            this.flag = flag;
            this.index = index;
            this.url = url;
        }

        boolean matches(String sourceKey, String vodId, String flag, int index, String url) {
            return this.index == index && Objects.equals(this.sourceKey, sourceKey)
                    && Objects.equals(this.vodId, vodId) && Objects.equals(this.flag, flag)
                    && Objects.equals(this.url, url);
        }
    }

    private static final class Load {
        volatile boolean cancelled;
        volatile Call call;
        Future<?> future;
    }

    private static final class Renderer {
        final ClockView view;
        final DanmakuContext context = DanmakuContext.create();
        boolean ready;
        boolean started;
        boolean running;

        Renderer(ClockView view) {
            this.view = view;
        }
    }

    private static final class ClockView extends DanmakuView {
        private Handler drawQueue;

        ClockView(Context context) {
            super(context);
        }

        @Override
        protected synchronized Looper getLooper(int type) {
            Looper looper = super.getLooper(type);
            drawQueue = new Handler(looper);
            return looper;
        }

        void afterDrawCommands(Runnable action) {
            drawQueue.post(() -> App.post(action));
        }
    }
}
