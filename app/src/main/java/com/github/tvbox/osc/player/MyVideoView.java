package com.github.tvbox.osc.player;

import android.content.Context;
import android.os.Looper;
import android.util.AttributeSet;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.player.danmu.DanmuSessionController;

import xyz.doikki.videoplayer.exo.ExoMediaPlayer;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.VideoView;

public class MyVideoView extends VideoView {
    private DanmuSessionController danmuSession;
    private long mediaGeneration;

    public MyVideoView(@NonNull Context context) {
        super(context, null);
    }

    public MyVideoView(@NonNull Context context, @Nullable AttributeSet attrs) {
        super(context, attrs, 0);
    }

    public MyVideoView(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public AbstractPlayer getMediaPlayer() {
        return mMediaPlayer;
    }

    public boolean isPlaybackAdvancing() {
        // Exo's legacy isPlaying() also returns true while waiting for data.
        if (mMediaPlayer instanceof ExoMediaPlayer) {
            return ((ExoMediaPlayer) mMediaPlayer).isPlaybackAdvancing();
        }
        return isPlaying();
    }

    public int[] getVideoSize(){
        return mVideoSize;
    }

    public void setDanmuSession(@Nullable DanmuSessionController session) {
        danmuSession = session;
    }

    @Override
    protected void setPlayState(int playState) {
        long generation = mediaGeneration;
        super.setPlayState(playState);
        // The video controller can synchronously retry or advance before super returns.
        notifyDanmu(generation, session -> {
            if (playState == getCurrentPlayState()) session.onVideoStateChanged();
        });
    }

    @Override
    public void seekTo(long pos) {
        boolean accepted = isInPlaybackState();
        long generation = mediaGeneration;
        super.seekTo(pos);
        if (accepted) notifyDanmu(generation, session -> session.onVideoSeek(pos));
    }

    @Override
    public void stopPlay() {
        notifyDanmu(++mediaGeneration, DanmuSessionController::onVideoReset);
        super.stopPlay();
    }

    @Override
    public void release() {
        notifyDanmu(++mediaGeneration, DanmuSessionController::onVideoReset);
        super.release();
    }

    private void notifyDanmu(long generation, DanmuAction action) {
        DanmuSessionController session = danmuSession;
        if (session == null || generation != mediaGeneration) return;
        Runnable notify = () -> {
            if (danmuSession == session && generation == mediaGeneration) action.run(session);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) notify.run();
        else App.post(notify);
    }

    private interface DanmuAction {
        void run(DanmuSessionController session);
    }
}
