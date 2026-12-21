using Windows.Foundation;
using Windows.Media.Control;

namespace LifeLog.Collector.Windows.Sources;

/// <summary>
/// 미디어 세션(GlobalSystemMediaTransportControlsSessionManager). 세션·속성·재생 상태가 바뀔 때
/// { time, app(AUMID), title, artist, album, playing }을 낸다. 같은 값이 이어지면 내지 않는다.
/// </summary>
public sealed class MediaSource : ISource
{
    public string Id => "media";
    private readonly object _lock = new();
    private Action<Dictionary<string, object?>>? _emit;
    private GlobalSystemMediaTransportControlsSessionManager? _mgr;
    private TypedEventHandler<GlobalSystemMediaTransportControlsSessionManager, SessionsChangedEventArgs>? _sessionsChanged;
    private readonly Dictionary<string, (string title, string artist, string album, bool playing)> _last = new();
    private readonly Dictionary<GlobalSystemMediaTransportControlsSession, (
        TypedEventHandler<GlobalSystemMediaTransportControlsSession, MediaPropertiesChangedEventArgs> props,
        TypedEventHandler<GlobalSystemMediaTransportControlsSession, PlaybackInfoChangedEventArgs> playback,
        string appId)> _hooked = new();
    private bool _disposed;

    public void Start(Action<Dictionary<string, object?>> emit)
    {
        _emit = emit;
        _ = InitAsync();
    }

    private async Task InitAsync()
    {
        GlobalSystemMediaTransportControlsSessionManager mgr;
        try
        {
            mgr = await GlobalSystemMediaTransportControlsSessionManager.RequestAsync();
        }
        catch (Exception)
        {
            return;
        }
        TypedEventHandler<GlobalSystemMediaTransportControlsSessionManager, SessionsChangedEventArgs> handler = (_, _) => HookAll();
        lock (_lock)
        {
            if (_disposed) return;
            _mgr = mgr;
            _sessionsChanged = handler;
        }
        mgr.SessionsChanged += handler;
        HookAll();
    }

    private void HookAll()
    {
        GlobalSystemMediaTransportControlsSessionManager? mgr;
        lock (_lock)
        {
            if (_disposed || _mgr is null) return;
            mgr = _mgr;
        }

        IReadOnlyList<GlobalSystemMediaTransportControlsSession> sessions;
        try { sessions = mgr.GetSessions(); }
        catch (Exception) { return; }

        var active = new HashSet<GlobalSystemMediaTransportControlsSession>(sessions);
        var toUnhook = new List<(
            GlobalSystemMediaTransportControlsSession s,
            TypedEventHandler<GlobalSystemMediaTransportControlsSession, MediaPropertiesChangedEventArgs> props,
            TypedEventHandler<GlobalSystemMediaTransportControlsSession, PlaybackInfoChangedEventArgs> playback)>();
        var toHook = new List<(
            GlobalSystemMediaTransportControlsSession s,
            TypedEventHandler<GlobalSystemMediaTransportControlsSession, MediaPropertiesChangedEventArgs> props,
            TypedEventHandler<GlobalSystemMediaTransportControlsSession, PlaybackInfoChangedEventArgs> playback)>();
        var toEmitStop = new List<string>();

        lock (_lock)
        {
            if (_disposed) return;

            foreach (var kv in _hooked.ToList())
            {
                if (active.Contains(kv.Key)) continue;
                _hooked.Remove(kv.Key);
                toUnhook.Add((kv.Key, kv.Value.props, kv.Value.playback));
                var appId = kv.Value.appId;
                if (!_hooked.Values.Any(v => v.appId == appId))
                {
                    if (_last.Remove(appId, out var prev) && prev.playing)
                        toEmitStop.Add(appId);
                }
            }

            foreach (var s in sessions)
            {
                if (_hooked.ContainsKey(s)) continue;
                string appId;
                try { appId = s.SourceAppUserModelId; }
                catch (Exception) { continue; }
                TypedEventHandler<GlobalSystemMediaTransportControlsSession, MediaPropertiesChangedEventArgs> propsHandler = (sess, args) => { _ = Report(sess); };
                TypedEventHandler<GlobalSystemMediaTransportControlsSession, PlaybackInfoChangedEventArgs> playbackHandler = (sess, args) => { _ = Report(sess); };
                _hooked[s] = (propsHandler, playbackHandler, appId);
                toHook.Add((s, propsHandler, playbackHandler));
            }
        }

        foreach (var (s, props, playback) in toUnhook)
        {
            try { s.MediaPropertiesChanged -= props; } catch { }
            try { s.PlaybackInfoChanged -= playback; } catch { }
        }

        foreach (var appId in toEmitStop)
        {
            _emit?.Invoke(new Dictionary<string, object?>
            {
                ["time"] = DateTime.UtcNow, ["app"] = appId, ["title"] = "", ["artist"] = "",
                ["album"] = "", ["playing"] = false,
            });
        }

        foreach (var (s, props, playback) in toHook)
        {
            try
            {
                s.MediaPropertiesChanged += props;
                s.PlaybackInfoChanged += playback;
                _ = Report(s);
            }
            catch (Exception)
            {
                lock (_lock) _hooked.Remove(s);
            }
        }
    }

    private async Task Report(GlobalSystemMediaTransportControlsSession s)
    {
        try
        {
            var p = await s.TryGetMediaPropertiesAsync();
            if (p is null) return;
            var info = s.GetPlaybackInfo();
            if (info is null) return;
            var playing = info.PlaybackStatus == GlobalSystemMediaTransportControlsSessionPlaybackStatus.Playing;
            var cur = (p.Title ?? "", p.Artist ?? "", p.AlbumTitle ?? "", playing);
            var app = s.SourceAppUserModelId;
            lock (_lock)
            {
                if (_disposed) return;
                if (_last.TryGetValue(app, out var prev) && prev == cur) return;
                _last[app] = cur;
            }
            _emit?.Invoke(new Dictionary<string, object?>
            {
                ["time"] = DateTime.UtcNow, ["app"] = app, ["title"] = cur.Item1, ["artist"] = cur.Item2,
                ["album"] = cur.Item3, ["playing"] = playing,
            });
        }
        catch (Exception)
        {
            // 세션이 사라진 뒤 속성 조회가 실패하는 경우. 무시한다.
        }
    }

    public void Dispose()
    {
        GlobalSystemMediaTransportControlsSessionManager? mgr;
        TypedEventHandler<GlobalSystemMediaTransportControlsSessionManager, SessionsChangedEventArgs>? sc;
        List<(
            GlobalSystemMediaTransportControlsSession s,
            TypedEventHandler<GlobalSystemMediaTransportControlsSession, MediaPropertiesChangedEventArgs> props,
            TypedEventHandler<GlobalSystemMediaTransportControlsSession, PlaybackInfoChangedEventArgs> playback)> unhook;
        lock (_lock)
        {
            if (_disposed) return;
            _disposed = true;
            mgr = _mgr;
            sc = _sessionsChanged;
            _mgr = null;
            _sessionsChanged = null;
            unhook = _hooked.Select(kv => (kv.Key, kv.Value.props, kv.Value.playback)).ToList();
            _hooked.Clear();
            _last.Clear();
        }
        if (mgr is not null && sc is not null)
        {
            try { mgr.SessionsChanged -= sc; } catch { }
        }
        foreach (var (s, props, playback) in unhook)
        {
            try { s.MediaPropertiesChanged -= props; } catch { }
            try { s.PlaybackInfoChanged -= playback; } catch { }
        }
    }
}
