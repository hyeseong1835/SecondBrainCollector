using System.Text.Json;
using Jint;
using Jint.Native;
using Jint.Native.Object;
using LifeLog.Core;

namespace LifeLog.Collector.Windows;

/// <summary>
/// JS 수집기 플러그인 하나. 엔진 인스턴스를 따로 가진다. 모든 호출은 디스패처 스레드에서만.
/// ctx의 모양은 Documents/수집기 호스트 API.md 3절.
/// </summary>
public sealed class JsPlugin
{
    public Manifest Manifest { get; }
    public string Dir { get; }
    private readonly Host _host;
    private Engine? _engine;
    private JsValue _default = JsValue.Undefined;
    private readonly Dictionary<string, List<JsValue>> _handlers = new();
    private readonly List<System.Threading.Timer> _timers = new();
    private int _failures;
    private int _generation;   // Stop마다 올린다. 멈춘 뒤 도착한 http 응답은 버린다
    public bool Disabled { get; private set; }
    /// <summary>역할 보고용: 지금 연속 실패 횟수와 마지막 핸들러 오류</summary>
    public int Failures => _failures;
    public string? LastError { get; private set; }
    public DateTimeOffset? LastErrorAt { get; private set; }
    public IEnumerable<string> SubscribedSources => _handlers.Keys;

    public JsPlugin(Manifest m, string dir, Host host)
    {
        Manifest = m; Dir = dir; _host = host;
    }

    public void Load()
    {
        var entry = Manifest.Runtimes.TryGetValue("js", out var e) ? e : throw new InvalidOperationException("js 런타임이 아닙니다");
        var code = File.ReadAllText(Path.Combine(Dir, entry));
        _engine = new Engine(o =>
        {
            o.Strict();
            o.TimeoutInterval(TimeSpan.FromSeconds(5));
            o.LimitMemory(64 * 1024 * 1024);
            o.LimitRecursion(200);
        });
        _engine.Modules.Add("main", code);
        var ns = _engine.Modules.Import("main");
        _default = ns.Get("default");
        if (!_default.IsObject()) throw new InvalidOperationException("main.js는 { start, stop }을 default export 해야 합니다");
    }

    public void Start()
    {
        var start = _default.AsObject().Get("start");
        if (start.IsUndefined()) throw new InvalidOperationException("start(ctx)가 없습니다");
        _engine!.Invoke(start, _default, [new Ctx(this, _host)]);
    }

    public void Stop()
    {
        Interlocked.Increment(ref _generation);
        foreach (var t in _timers) t.Dispose();
        _timers.Clear();
        if (_engine is null || !_default.IsObject()) return;
        var stop = _default.AsObject().Get("stop");
        if (stop.IsUndefined()) return;
        Guard(() => _engine.Invoke(stop, _default, [new Ctx(this, _host)]));
    }

    public void Deliver(string source, Dictionary<string, object?> ev)
    {
        if (Disabled || !_handlers.TryGetValue(source, out var list)) return;
        foreach (var fn in list)
            Guard(() => _engine!.Invoke(fn, JsValue.Undefined, [ev]));
    }

    /// <summary>핸들러 예외를 격리한다. 연속 5회면 플러그인을 끈다(Documents/수집기 호스트 API.md 4절).</summary>
    private void Guard(Action a)
    {
        try { a(); _failures = 0; }
        catch (Exception e)
        {
            _failures++;
            LastError = e.Message; LastErrorAt = DateTimeOffset.UtcNow;
            _host.Log($"[{Manifest.Id}] 핸들러 실패 {_failures}회: {e.Message}");
            if (_failures >= 5 && !Disabled)
            {
                Disabled = true;
                _host.Log($"[{Manifest.Id}] 연속 실패로 이 기기에서 끕니다");
                _host.DisablePlugin(this);
            }
        }
    }

    // ---- ctx: JS에서 ctx.on(...) 처럼 소문자 이름으로 부른다 ----
    public sealed class Ctx
    {
        private readonly JsPlugin _p;
        private readonly Host _h;
        public SpanApi span { get; }
        public EventApi @event { get; }
        public StateApi state { get; }
        public FileApi file { get; }
        public SecretsApi secrets { get; }

        public Ctx(JsPlugin p, Host h)
        {
            _p = p; _h = h;
            span = new SpanApi(p, h); @event = new EventApi(p, h); state = new StateApi(p, h); file = new FileApi(p, h); secrets = new SecretsApi(p, h);
        }

        /// <summary>
        /// 원시 기능 http(Documents/수집기 호스트 API.md 3절). 권한 `http:&lt;호스트&gt;`(`*.naver.com` 같은 와일드카드 가능).
        /// ctx.http(url, { method?, headers?, body?, timeout_ms? }, res => …). 디스패처를 막지 않도록 비동기이고,
        /// 콜백은 디스패처에서 { status, ok, text, error? }로 불린다(본문은 최대 4MB, 넘으면 자른다).
        /// </summary>
        public void http(string url, JsValue opts, JsValue callback)
        {
            if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || (uri.Scheme != "https" && uri.Scheme != "http"))
                throw new InvalidOperationException("http 주소가 아닙니다: " + url);
            if (!HttpAllowed(_h.GrantedOf(_p), uri.Host)) throw new InvalidOperationException("권한이 허용되지 않았습니다: http:" + uri.Host);
            if (!callback.IsObject()) throw new InvalidOperationException("http 콜백이 없습니다");
            var method = "GET"; string? body = null; var timeout = 20000; var headers = new List<(string, string)>();
            if (opts.IsObject())
            {
                var o = opts.AsObject();
                if (o.Get("method") is { } m && m.IsString()) method = m.AsString().ToUpperInvariant();
                if (o.Get("body") is { } b && b.IsString()) body = b.AsString();
                if (o.Get("timeout_ms") is { } t && t.IsNumber()) timeout = Math.Clamp((int)t.AsNumber(), 1000, 60000);
                if (o.Get("headers") is { } hs && hs.IsObject())
                    foreach (var (k, d) in hs.AsObject().GetOwnProperties())
                        if (d.Value is { } v && !v.IsUndefined() && !v.IsNull()) headers.Add((k.ToString(), v.ToString()));
            }
            var gen = Volatile.Read(ref _p._generation);
            _ = Task.Run(async () =>
            {
                Dictionary<string, object?> res;
                try
                {
                    using var req = new HttpRequestMessage(new HttpMethod(method), uri);
                    foreach (var (k, v) in headers)
                        if (!req.Headers.TryAddWithoutValidation(k, v) && body is not null) { req.Content ??= new StringContent(body); req.Content.Headers.TryAddWithoutValidation(k, v); }
                    if (body is not null && req.Content is null) req.Content = new StringContent(body);
                    using var cts = new CancellationTokenSource(timeout);
                    using var resp = await Http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, cts.Token);
                    await using var stream = await resp.Content.ReadAsStreamAsync(cts.Token);
                    var buf = new byte[MaxBody]; var n = 0;
                    while (n < buf.Length) { var r = await stream.ReadAsync(buf.AsMemory(n), cts.Token); if (r <= 0) break; n += r; }
                    var charset = resp.Content.Headers.ContentType?.CharSet;
                    var enc = System.Text.Encoding.UTF8;
                    try { if (!string.IsNullOrEmpty(charset)) enc = System.Text.Encoding.GetEncoding(charset.Trim('"')); } catch (ArgumentException) { }
                    res = new() { ["status"] = (int)resp.StatusCode, ["ok"] = resp.IsSuccessStatusCode, ["text"] = enc.GetString(buf, 0, n), ["truncated"] = n >= buf.Length };
                }
                catch (Exception e) { res = new() { ["status"] = 0, ["ok"] = false, ["text"] = "", ["error"] = e.Message }; }
                _h.Dispatcher.Post(() =>
                {
                    if (Volatile.Read(ref _p._generation) != gen || _p.Disabled || _p._engine is null) return;
                    _p.Guard(() => _p._engine.Invoke(callback, JsValue.Undefined, [JsValue.FromObject(_p._engine, res)]));
                });
            });
        }

        private const int MaxBody = 4 * 1024 * 1024;
        private static readonly HttpClient Http = new(new SocketsHttpHandler { UseCookies = false, AutomaticDecompression = System.Net.DecompressionMethods.All, PooledConnectionLifetime = TimeSpan.FromMinutes(10) })
        { Timeout = Timeout.InfiniteTimeSpan };

        /// <summary>`http:apis.naver.com`은 그 호스트만, `http:*.naver.com`은 naver.com과 그 하위 호스트.</summary>
        public static bool HttpAllowed(IEnumerable<string> granted, string host)
        {
            foreach (var cap in granted)
            {
                if (!cap.StartsWith("http:")) continue;
                var pat = cap[5..];
                if (string.Equals(pat, host, StringComparison.OrdinalIgnoreCase)) return true;
                if (pat.StartsWith("*.") && (host.EndsWith(pat[1..], StringComparison.OrdinalIgnoreCase) || string.Equals(host, pat[2..], StringComparison.OrdinalIgnoreCase))) return true;
            }
            return false;
        }

        public void on(string source, JsValue handler)
        {
            _h.RequireCapability(_p, "event:" + source);
            if (!_p._handlers.TryGetValue(source, out var list)) _p._handlers[source] = list = new();
            list.Add(handler);
        }

        public void every(string interval, JsValue fn)
        {
            _h.RequireCapability(_p, "timer");
            var period = Intervals.Parse(interval);
            var timer = new System.Threading.Timer(_ => _h.Dispatcher.Post(() => _p.Guard(() => _p._engine!.Invoke(fn, JsValue.Undefined, []))), null, period, period);
            _p._timers.Add(timer);
        }

        public JsValue settings => JsValue.FromObject(_p._engine!, Json.ToClr(_h.SettingsOf(_p)));
        public JsValue privacy => settings;   // privacy 값도 같은 settings jsonb에 들어 있다
        public bool has(string capability) => _h.HasCapability(_p, capability);
        public DateTime now() => _h.Now().UtcDateTime;
        public void log(string level, string msg) => _h.Log($"[{_p.Manifest.Id}] {level}: {msg}");
        public void log(string msg) => _h.Log($"[{_p.Manifest.Id}] {msg}");
    }

    public sealed class SpanApi
    {
        private readonly JsPlugin _p; private readonly Host _h;
        public SpanApi(JsPlugin p, Host h) { _p = p; _h = h; }

        public string open(string output, JsValue row)
        {
            var (o, cols, start, _) = _h.ParseRow(_p, output, row, needStart: true);
            return _h.Spans.Open(_p.Manifest, o, start!.Value, cols).ToString();
        }
        public void update(string id, JsValue patch)
        {
            if (!_h.Spans.Update(Guid.Parse(id), _h.Now(), Json.ToCols(patch)))
                _h.Log($"[{_p.Manifest.Id}] 열린 구간이 아니어서 update를 건너뜀: {id}");
        }
        public void close(string id, JsValue end)
        {
            if (!_h.Spans.Close(Guid.Parse(id), Json.ToTime(end) ?? _h.Now()))
                _h.Log($"[{_p.Manifest.Id}] 열린 구간이 아니어서 close를 건너뜀: {id}");
        }
        public string put(string output, JsValue row, JsValue? opts = null)
        {
            var (o, cols, start, end) = _h.ParseRow(_p, output, row, needStart: true, needEnd: true);
            var key = opts is { } op && op.IsObject() && op.AsObject().Get("key") is { } k && !k.IsUndefined() && !k.IsNull() ? k.ToString() : null;
            return _h.Spans.Put(_p.Manifest, o, start!.Value, end!.Value, cols, key).ToString();
        }
        public void delete(string output, string id)
        {
            var o = _p.Manifest.FindOutput(output) ?? throw new InvalidOperationException("없는 출력: " + output);
            _h.Spans.Delete(_p.Manifest, o, Guid.Parse(id));
        }
    }

    public sealed class EventApi
    {
        private readonly JsPlugin _p; private readonly Host _h;
        public EventApi(JsPlugin p, Host h) { _p = p; _h = h; }
        public string emit(string output, JsValue row, JsValue? opts = null)
        {
            var (o, cols, time, _) = _h.ParseRow(_p, output, row, needTime: true);
            var key = opts is { } op && op.IsObject() && op.AsObject().Get("key") is { } k && !k.IsUndefined() && !k.IsNull() ? k.ToString() : null;
            return _h.Spans.Emit(_p.Manifest, o, time!.Value, cols, key).ToString();
        }
    }

    /// <summary>
    /// 원시 기능: 파일 읽기(Documents/수집기 호스트 API.md 3절). 권한 `file:read:&lt;경로 접두어&gt;`가 허용된 경로 아래만 읽는다.
    /// 경로의 `~`는 사용자 프로필, `%VAR%`는 환경 변수로 푼다. 쓰기는 없다.
    /// </summary>
    public sealed class FileApi
    {
        private readonly JsPlugin _p; private readonly Host _h;
        public FileApi(JsPlugin p, Host h) { _p = p; _h = h; }

        public static string Expand(string p)
        {
            p = Environment.ExpandEnvironmentVariables(p);
            if (p == "~" || p.StartsWith("~/") || p.StartsWith("~\\"))
                p = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), p.Length > 1 ? p[2..] : "");
            return Path.GetFullPath(p);
        }

        private string Allow(string path)
        {
            var full = Expand(path);
            foreach (var cap in _h.GrantedOf(_p))
            {
                if (!cap.StartsWith("file:read:")) continue;
                var prefix = Expand(cap["file:read:".Length..]).TrimEnd('\\', '/');
                if (string.Equals(full, prefix, StringComparison.OrdinalIgnoreCase) ||
                    full.StartsWith(prefix + Path.DirectorySeparatorChar, StringComparison.OrdinalIgnoreCase)) return full;
            }
            throw new InvalidOperationException("권한이 허용되지 않았습니다: file:read:" + path);
        }

        /// <summary>디렉터리 항목. [{ path, name, dir, size, mtime }]. pattern은 "*.jsonl" 같은 글롭(기본 "*").</summary>
        public JsValue list(string dir, string? pattern = null, bool recursive = false)
        {
            var d = Allow(dir);
            if (!Directory.Exists(d)) return JsValue.FromObject(_p._engine!, Array.Empty<object>());
            var opt = recursive ? SearchOption.AllDirectories : SearchOption.TopDirectoryOnly;
            var pat = string.IsNullOrEmpty(pattern) ? "*" : pattern;
            var items = new List<object>();
            foreach (var e in new DirectoryInfo(d).EnumerateFileSystemInfos(pat, opt))
            {
                var isDir = e is DirectoryInfo;
                items.Add(new Dictionary<string, object?>
                {
                    ["path"] = e.FullName, ["name"] = e.Name, ["dir"] = isDir,
                    ["size"] = isDir ? 0L : ((FileInfo)e).Length, ["mtime"] = e.LastWriteTimeUtc.ToString("o"),
                });
            }
            return JsValue.FromObject(_p._engine!, items.ToArray());
        }

        /// <summary>{ size, mtime } 또는 null.</summary>
        public JsValue stat(string path)
        {
            var f = new FileInfo(Allow(path));
            if (!f.Exists) return JsValue.Null;
            return JsValue.FromObject(_p._engine!, new Dictionary<string, object?> { ["size"] = f.Length, ["mtime"] = f.LastWriteTimeUtc.ToString("o") });
        }

        /// <summary>
        /// UTF-8 텍스트 읽기. opts { from: 바이트 오프셋(기본 0), max: 최대 바이트(기본 4MB) } → { text, next, size, eof }.
        /// 끝까지 못 읽었으면 마지막 줄바꿈까지만 돌려주고 next는 그 다음 바이트를 가리킨다(줄 단위 이어 읽기용).
        /// </summary>
        public JsValue read(string path, JsValue? opts = null)
        {
            var full = Allow(path);
            long from = 0; int max = 4 * 1024 * 1024;
            if (opts is { } o && o.IsObject())
            {
                var ob = o.AsObject();
                if (ob.Get("from") is { } f && f.IsNumber()) from = (long)f.AsNumber();
                if (ob.Get("max") is { } m && m.IsNumber()) max = (int)m.AsNumber();
            }
            using var fs = new FileStream(full, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
            var size = fs.Length;
            if (from >= size) return JsValue.FromObject(_p._engine!, new Dictionary<string, object?> { ["text"] = "", ["next"] = size, ["size"] = size, ["eof"] = true });
            fs.Position = from;
            var buf = new byte[(int)Math.Min(max, size - from)];
            var n = 0; while (n < buf.Length) { var r = fs.Read(buf, n, buf.Length - n); if (r <= 0) break; n += r; }
            var eof = from + n >= size;
            if (!eof)
            {
                var cut = Array.LastIndexOf(buf, (byte)'\n', n - 1);
                if (cut >= 0) n = cut + 1;
            }
            var text = System.Text.Encoding.UTF8.GetString(buf, 0, n);
            return JsValue.FromObject(_p._engine!, new Dictionary<string, object?> { ["text"] = text, ["next"] = from + n, ["size"] = size, ["eof"] = eof });
        }
    }

    /// <summary>
    /// 이 PC에 DPAPI로 보관한 플러그인 비밀값(SecretStore). 권한 `secret:&lt;키&gt;` + 매니페스트 `x-secrets`에 선언한 키만.
    /// 값은 사용자가 데스크톱 설정 화면에서 넣는다. 없으면 null.
    /// </summary>
    public sealed class SecretsApi
    {
        private readonly JsPlugin _p; private readonly Host _h;
        public SecretsApi(JsPlugin p, Host h) { _p = p; _h = h; }
        public string? get(string key)
        {
            _h.RequireCapability(_p, "secret:" + key);
            return SecretStore.Get(_p.Manifest.Id, key);
        }
        public bool has(string key) => _h.HasCapability(_p, "secret:" + key) && SecretStore.Has(_p.Manifest.Id, key);
    }

    public sealed class StateApi
    {
        private readonly JsPlugin _p; private readonly Host _h;
        public StateApi(JsPlugin p, Host h) { _p = p; _h = h; }
        public JsValue get(string key)
        {
            var v = _h.StateGet(_p, key);
            return v is null ? JsValue.Undefined : JsValue.FromObject(_p._engine!, Json.ToClr(v.Value));
        }
        public void set(string key, JsValue value) => _h.StateSet(_p, key, Json.FromJs(value));
    }
}

public static class Intervals
{
    /// <summary>"500ms" "30s" "15m" "1h" "1d"</summary>
    public static TimeSpan Parse(string s)
    {
        s = s.Trim();
        if (s.EndsWith("ms")) return TimeSpan.FromMilliseconds(double.Parse(s[..^2]));
        var n = double.Parse(s[..^1]);
        return s[^1] switch
        {
            's' => TimeSpan.FromSeconds(n), 'm' => TimeSpan.FromMinutes(n), 'h' => TimeSpan.FromHours(n), 'd' => TimeSpan.FromDays(n),
            _ => throw new FormatException("기간 형식이 아닙니다: " + s),
        };
    }
}

/// <summary>JS 값 ↔ CLR/JSON 변환.</summary>
public static class Json
{
    public static object? ToClr(JsonElement e) => e.ValueKind switch
    {
        JsonValueKind.Object => e.EnumerateObject().ToDictionary(p => p.Name, p => ToClr(p.Value)),
        JsonValueKind.Array => e.EnumerateArray().Select(ToClr).ToList(),
        JsonValueKind.String => e.GetString(),
        JsonValueKind.Number => e.TryGetInt64(out var l) ? l : e.GetDouble(),
        JsonValueKind.True => true,
        JsonValueKind.False => false,
        _ => null,
    };

    public static string FromJs(JsValue v) => JsonSerializer.Serialize(Plain(v.ToObject()));

    /// <summary>JS 객체 → 열 사전. 값은 JSON으로 직렬화 가능한 CLR 값으로 바꾼다.</summary>
    public static Dictionary<string, object?> ToCols(JsValue v)
    {
        if (!v.IsObject()) throw new InvalidOperationException("행은 객체여야 합니다");
        var d = new Dictionary<string, object?>();
        foreach (var (k, desc) in v.AsObject().GetOwnProperties())
            d[k.ToString()] = Plain(desc.Value.ToObject());
        return d;
    }

    private static object? Plain(object? o) => o switch
    {
        null => null,
        DateTime dt => new DateTimeOffset(dt.Kind == DateTimeKind.Unspecified ? DateTime.SpecifyKind(dt, DateTimeKind.Utc) : dt).ToUniversalTime().ToString("O"),
        System.Dynamic.ExpandoObject ex => ((IDictionary<string, object?>)ex).ToDictionary(kv => kv.Key, kv => Plain(kv.Value)),
        IDictionary<string, object?> dict => dict.ToDictionary(kv => kv.Key, kv => Plain(kv.Value)),
        object[] arr => arr.Select(Plain).ToList(),
        _ => o,
    };

    public static DateTimeOffset? ToTime(object? v) => v switch
    {
        null => null,
        DateTimeOffset dto => dto,
        DateTime dt => new DateTimeOffset(dt.Kind == DateTimeKind.Unspecified ? DateTime.SpecifyKind(dt, DateTimeKind.Utc) : dt),
        double ms => DateTimeOffset.FromUnixTimeMilliseconds((long)ms),
        long ms => DateTimeOffset.FromUnixTimeMilliseconds(ms),
        string s => DateTimeOffset.Parse(s),
        JsValue jv => jv.IsUndefined() || jv.IsNull() ? null : ToTime(jv.ToObject()),
        _ => throw new InvalidOperationException("시각이 아닙니다: " + v),
    };
}
