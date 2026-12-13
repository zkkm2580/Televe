package io.library.exo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.util.Log;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Video surface backed by libVLC. Decoding is fully handled by VLC (hardware first, software fallback). */
public class PlayerView extends FrameLayout {
    private static final String TAG = "PlayerView";

    private final SurfaceView mSurfaceView;
    private final View mShutterView;

    public enum State {
        NONE, IDLE, BUFFERING, READY, ENDED
    }

    public interface EventListener {
        void onStateChanged(State state);
        void onFirstFrameRendered();
        void onError(int param1, int param2, Exception cause);
        default void onTracksChanged(boolean hasVideo, boolean hasAudio) {}
    }

    public static final float ASPECT_ORIGIN = 0f;
    public static final float ASPECT_FILL = -1f;
    public static final float ASPECT_ZOOM = -2f;

    private int mVideoWidth;
    private int mVideoHeight;
    private float mAspectRatio = ASPECT_ORIGIN;
    private LibVLC mLibVLC;
    private MediaPlayer mMediaPlayer;
    private Media mCurrentMedia;
    private Uri mCurrentUri;
    private String mVideoDecoder;
    private String mAudioDecoder;
    private boolean mHasVideo;
    private boolean mHasAudio;
    private boolean mFirstFrame;
    private Exception mLastError;
    private final CopyOnWriteArrayList<EventListener> mEventListeners = new CopyOnWriteArrayList<>();

    public PlayerView(Context context) {
        this(context, null);
    }

    public PlayerView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public PlayerView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        mSurfaceView = new SurfaceView(context);
        mSurfaceView.setZOrderMediaOverlay(true);
        addView(mSurfaceView,
                new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        mShutterView = new View(context);
        mShutterView.setBackgroundColor(Color.BLACK);
        addView(mShutterView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        createPlayer();
    }

    public void addEventListener(EventListener listener) {
        mEventListeners.add(listener);
    }

    public void removeEventListener(EventListener listener) {
        mEventListeners.remove(listener);
    }

    /** VLC decodes in software when needed, so an "exceeds capabilities" hard failure is not expected. */
    public static boolean exceedsDecoderCapabilities(Exception error) {
        return false;
    }

    public float getAspectRatio() {
        return mAspectRatio;
    }

    /** Lightweight playback snapshot; replaces the old Media3-dependent PlaybackInfo. */
    public static class PlaybackInfo {
        public int width = -1;
        public int height = -1;
        public float frameRate;
        public int videoBitrate;
        public int audioBitrate;
        public String videoCodec;
        public String audioCodec;
        public String videoDecoder;
        public String audioDecoder;
        public int audioSampleRate;
        public int audioChannels;
        public String audioLanguage;
        public long bufferedDurationMs = -1;
        public long positionMs;
        public long lengthMs;
        public boolean live;
        public String error;
    }

    public PlaybackInfo getPlaybackInfo() {
        PlaybackInfo info = new PlaybackInfo();
        MediaPlayer player = mMediaPlayer;
        info.width = mVideoWidth;
        info.height = mVideoHeight;
        info.videoDecoder = mVideoDecoder;
        info.audioDecoder = mAudioDecoder;
        info.videoCodec = mVideoCodec;
        info.audioCodec = mAudioCodec;
        info.audioSampleRate = mAudioSampleRate;
        info.audioChannels = mAudioChannels;
        info.audioLanguage = mAudioLanguage;
        info.error = mLastError == null ? null : mLastError.getMessage();
        if (player != null) {
            try {
                IMedia.VideoTrack video = player.getCurrentVideoTrack();
                if (video != null) {
                    if (video.width > 0) info.width = video.width;
                    if (video.height > 0) info.height = video.height;
                    if (video.frameRateDen > 0)
                        info.frameRate = (float) video.frameRateNum / video.frameRateDen;
                    info.videoBitrate = video.bitrate;
                    info.videoCodec = notEmpty(video.codec) ? video.codec : info.videoCodec;
                }
                MediaPlayer.TrackDescription[] audioTracks = player.getAudioTracks();
                if (audioTracks != null) {
                    for (MediaPlayer.TrackDescription track : audioTracks) {
                        if (track != null && track.id == player.getAudioTrack()) {
                            info.audioCodec = notEmpty(track.name) ? track.name : info.audioCodec;
                            break;
                        }
                    }
                }
                long length = player.getLength();
                info.lengthMs = length > 0 ? length : -1;
                info.positionMs = player.getTime();
                info.live = length <= 0;
                if (length > 0) info.bufferedDurationMs = length;
            } catch (Exception ignored) {
                // Playback info is best-effort.
            }
        }
        return info;
    }

    private String mVideoCodec;
    private String mAudioCodec;
    private int mAudioSampleRate;
    private int mAudioChannels;
    private String mAudioLanguage;

    private static boolean notEmpty(String value) {
        return value != null && !value.isEmpty() && !"und".equals(value);
    }

    public void setAspectRatio(float aspectRatio) {
        if (mAspectRatio != aspectRatio) {
            mAspectRatio = aspectRatio;
            requestLayout();
        }
    }

    /** The source type hint is unused by VLC; kept for API compatibility with the caller. */
    public void setUri(Uri uri, int type) {
        mShutterView.setVisibility(VISIBLE);
        if (mLibVLC == null) return;
        if (!uri.equals(mCurrentUri)) {
            mVideoWidth = 0;
            mVideoHeight = 0;
            mLastError = null;
            mFirstFrame = false;
            mHasVideo = false;
            mHasAudio = false;
            mVideoCodec = null;
            mAudioCodec = null;
        }
        releaseMedia();
        mCurrentUri = uri;
        try {
            mCurrentMedia = new Media(mLibVLC, uri);
            // Hardware decoding first with automatic software fallback.
            mCurrentMedia.setHWDecoderEnabled(true, true);
            // Low-latency live TV options.
            mCurrentMedia.addOption(":network-caching=1000");
            mCurrentMedia.addOption(":clock-jitter=0");
            mCurrentMedia.addOption(":clock-synchro=0");
            mMediaPlayer.setMedia(mCurrentMedia);
            mCurrentMedia.release();
            mMediaPlayer.play();
            notifyEvent(State.BUFFERING);
        } catch (RuntimeException error) {
            mLastError = error;
            notifyError(0, 0, error);
        }
    }

    private void releaseMedia() {
        if (mMediaPlayer == null) return;
        try {
            mMediaPlayer.stop();
        } catch (Exception ignored) {
        }
    }

    public int getVideoWidth() {
        return mVideoWidth;
    }

    public int getVideoHeight() {
        return mVideoHeight;
    }

    private void createPlayer() {
        List<String> options = new ArrayList<>();
        options.add("--no-drop-late-frames");
        options.add("--no-skip-frames");
        options.add("--avcodec-hw=any");
        options.add("--no-video-title-show");
        options.add("--aout=opensles");
        mLibVLC = new LibVLC(getContext(), options);
        mMediaPlayer = new MediaPlayer(mLibVLC);
        mMediaPlayer.setEventListener(mVlcEventListener);
        IVLCVout vout = mMediaPlayer.getVLCVout();
        vout.setVideoView(mSurfaceView);
        vout.attachViews(mVideoLayoutListener);
    }

    private final IVLCVout.OnNewVideoLayoutListener mVideoLayoutListener =
            new IVLCVout.OnNewVideoLayoutListener() {
                @Override
                public void onNewVideoLayout(IVLCVout vout, int width, int height,
                                             int visibleWidth, int visibleHeight, int sarNum, int sarDen) {
                    int w = visibleWidth > 0 ? visibleWidth : width;
                    int h = visibleHeight > 0 ? visibleHeight : height;
                    if (sarNum > 0 && sarDen > 0 && w > 0) w = Math.round(w * sarNum / (float) sarDen);
                    if (w > 0 && h > 0 && (mVideoWidth != w || mVideoHeight != h)) {
                        mVideoWidth = w;
                        mVideoHeight = h;
                        post(() -> requestLayout());
                    }
                }
            };

    private final MediaPlayer.EventListener mVlcEventListener = event -> {
        switch (event.type) {
            case MediaPlayer.Event.Opening:
                post(() -> notifyEvent(State.BUFFERING));
                break;
            case MediaPlayer.Event.Buffering:
                if (event.getBuffering() >= 1f) post(() -> notifyEvent(State.READY));
                break;
            case MediaPlayer.Event.Playing:
                post(() -> {
                    readTrackInfo();
                    notifyEvent(State.READY);
                });
                break;
            case MediaPlayer.Event.Vout:
                post(() -> {
                    if (!mFirstFrame && mHasVideo) {
                        mFirstFrame = true;
                        notifyFirstFrameRendered();
                    }
                });
                break;
            case MediaPlayer.Event.EndReached:
                post(() -> notifyEvent(State.ENDED));
                break;
            case MediaPlayer.Event.EncounteredError:
                post(() -> {
                    mLastError = new IllegalStateException("VLC playback error");
                    notifyError(0, 0, mLastError);
                });
                break;
            case MediaPlayer.Event.ESAdded:
            case MediaPlayer.Event.ESSelected:
                post(() -> readTrackInfo());
                break;
            default:
                break;
        }
    };

    private void readTrackInfo() {
        MediaPlayer player = mMediaPlayer;
        if (player == null) return;
        boolean video = player.getVideoTracks() != null && player.getVideoTracks().length > 0;
        boolean audio = player.getAudioTracks() != null && player.getAudioTracks().length > 0;
        if (video != mHasVideo || audio != mHasAudio) {
            mHasVideo = video;
            mHasAudio = audio;
            for (EventListener listener : mEventListeners) listener.onTracksChanged(video, audio);
        }
        IMedia.VideoTrack track = player.getCurrentVideoTrack();
        if (track != null) {
            mVideoCodec = notEmpty(track.codec) ? track.codec : mVideoCodec;
            int w = track.width > 0 ? (track.sarNum > 0 && track.sarDen > 0
                    ? Math.round(track.width * track.sarNum / (float) track.sarDen) : track.width) : 0;
            if (w > 0 && track.height > 0 && (mVideoWidth != w || mVideoHeight != track.height)) {
                mVideoWidth = w;
                mVideoHeight = track.height;
                requestLayout();
            }
        }
        mVlcDecoder = true;
        mVideoDecoder = "VLC (" + (video ? "video" : "audio") + ")";
        mAudioDecoder = "VLC";
    }

    private boolean mVlcDecoder;

    public void stop() {
        mShutterView.setVisibility(VISIBLE);
        releaseMedia();
    }

    public void release() {
        if (mMediaPlayer != null) {
            try {
                IVLCVout vout = mMediaPlayer.getVLCVout();
                if (vout.areViewsAttached()) vout.detachViews();
            } catch (Exception ignored) {
            }
            mMediaPlayer.setEventListener(null);
            mMediaPlayer.release();
            mMediaPlayer = null;
        }
        if (mLibVLC != null) {
            mLibVLC.release();
            mLibVLC = null;
        }
        mCurrentMedia = null;
        mVideoWidth = 0;
        mVideoHeight = 0;
        mVideoDecoder = null;
        mAudioDecoder = null;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int videoWidth = getVideoWidth();
        int videoHeight = getVideoHeight();
        if (mAspectRatio > 0) {
            videoHeight = 1080;
            videoWidth = Math.round(videoHeight * mAspectRatio);
        } else if (mAspectRatio == ASPECT_ZOOM && (videoWidth <= 0 || videoHeight <= 0)) {
            videoWidth = 1920;
            videoHeight = 1080;
        }

        int width = getDefaultSize(videoWidth, widthMeasureSpec);
        int height = getDefaultSize(videoHeight, heightMeasureSpec);

        if (mAspectRatio != ASPECT_FILL && videoWidth > 0 && videoHeight > 0) {
            int widthSpecMode = MeasureSpec.getMode(widthMeasureSpec);
            int widthSpecSize = MeasureSpec.getSize(widthMeasureSpec);
            int heightSpecMode = MeasureSpec.getMode(heightMeasureSpec);
            int heightSpecSize = MeasureSpec.getSize(heightMeasureSpec);

            if (widthSpecMode == MeasureSpec.EXACTLY && heightSpecMode == MeasureSpec.EXACTLY) {
                width = widthSpecSize;
                height = heightSpecSize;
                if (mAspectRatio == ASPECT_ZOOM) {
                    if (videoWidth * height < width * videoHeight) {
                        height = width * videoHeight / videoWidth;
                    } else if (videoWidth * height > width * videoHeight) {
                        width = height * videoWidth / videoHeight;
                    }
                } else if (videoWidth * height < width * videoHeight) {
                    width = height * videoWidth / videoHeight;
                } else if (videoWidth * height > width * videoHeight) {
                    height = width * videoHeight / videoWidth;
                }
            } else if (widthSpecMode == MeasureSpec.EXACTLY) {
                width = widthSpecSize;
                height = width * videoHeight / videoWidth;
                if (heightSpecMode == MeasureSpec.AT_MOST && height > heightSpecSize) {
                    height = heightSpecSize;
                }
            } else if (heightSpecMode == MeasureSpec.EXACTLY) {
                height = heightSpecSize;
                width = height * videoWidth / videoHeight;
                if (widthSpecMode == MeasureSpec.AT_MOST && width > widthSpecSize) {
                    width = widthSpecSize;
                }
            } else {
                width = videoWidth;
                height = videoHeight;
                if (heightSpecMode == MeasureSpec.AT_MOST && height > heightSpecSize) {
                    height = heightSpecSize;
                    width = height * videoWidth / videoHeight;
                }
                if (widthSpecMode == MeasureSpec.AT_MOST && width > widthSpecSize) {
                    width = widthSpecSize;
                    height = width * videoHeight / videoWidth;
                }
            }
        }
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    public interface FrameCallback {
        void onFrame(Bitmap bitmap, Exception error);
    }

    public void captureFrame(FrameCallback callback) {
        Bitmap bitmap = null;
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                throw new IllegalStateException("Surface snapshots require Android 7.0");
            }
            bitmap = Bitmap.createBitmap(getWidth(), getHeight(), Bitmap.Config.ARGB_8888);
            Bitmap frame = bitmap;
            PixelCopy.request(mSurfaceView, frame, result -> {
                if (result == PixelCopy.SUCCESS) {
                    callback.onFrame(frame, null);
                } else {
                    frame.recycle();
                    callback.onFrame(null, new IllegalStateException("PixelCopy: " + result));
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (Exception error) {
            if (bitmap != null) bitmap.recycle();
            callback.onFrame(null, error);
        }
    }

    private void notifyEvent(State state) {
        for (EventListener listener : mEventListeners) listener.onStateChanged(state);
    }

    private void notifyFirstFrameRendered() {
        mShutterView.setVisibility(GONE);
        requestLayout();
        for (EventListener listener : mEventListeners) listener.onFirstFrameRendered();
    }

    private void notifyError(int param1, int param2, Exception cause) {
        for (EventListener listener : mEventListeners) listener.onError(param1, param2, cause);
    }

    /** Source type hint kept for API compatibility; VLC auto-detects all formats. */
    public static int getFixedSourceType(Uri uri) {
        return 0;
    }

    public static boolean isWebUri(Uri uri) {
        final String scheme = uri != null ? uri.getScheme() : "";
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }

    public static boolean isMulticastUri(Uri uri) {
        final String scheme = uri != null ? uri.getScheme() : "";
        return "rtp".equalsIgnoreCase(scheme) || "igmp".equalsIgnoreCase(scheme)
                || "udp".equalsIgnoreCase(scheme);
    }
}
