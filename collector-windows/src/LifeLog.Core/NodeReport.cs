using System.Globalization;
using System.Text.Json.Nodes;

namespace LifeLog.Core;

/// <summary>
/// 기기 역할 보고(하트비트 meta.reports) 공용 모양. 계약: Documents/기기 역할 보고 계약.md.
/// 수집기·데스크톱이 같은 모델·같은 JSON 변환·같은 길이 제한을 쓴다(서버 NodeReports.cs와 같은 상한).
/// </summary>
public static class ReportTone
{
    public const string Ok = "ok", Info = "info", Warn = "warn", Err = "err", Idle = "idle", Off = "off";
}

public sealed record ReportLogLine(DateTimeOffset At, string Level, string Msg);

/// <summary>화면의 버튼. Id가 곧 /nodes/{id}/commands의 kind다(영소문자·숫자·-·_ 1~41자).</summary>
public sealed record ReportAction(string Id, string Label, bool Danger = false);

public sealed class NodeReport
{
    public const int MaxLogLines = 20, MaxActions = 8, MaxDetail = 24;

    public string State { get; init; } = "";
    public string Label { get; init; } = "";
    public string Tone { get; init; } = ReportTone.Idle;
    public string? Summary { get; init; }
    public Dictionary<string, string> Detail { get; init; } = new();
    public DateTimeOffset? LastRunAt { get; init; }
    public DateTimeOffset? LastOkAt { get; init; }
    public DateTimeOffset? NextRunAt { get; init; }
    public string? Error { get; init; }
    public int? ConsecutiveFailures { get; init; }
    public double? Progress { get; init; }
    public IReadOnlyList<ReportLogLine> Log { get; init; } = [];
    public IReadOnlyList<ReportAction> Actions { get; init; } = [];
    public int StaleAfterSec { get; init; } = 300;

    public JsonObject ToJson()
    {
        var o = new JsonObject
        {
            ["state"] = Clip(State, 64) ?? "",
            ["label"] = Clip(Label, 48) ?? "",
            ["tone"] = IsTone(Tone) ? Tone : ReportTone.Idle,
        };
        if (Clip(Summary, 300) is { } s) o["summary"] = s;
        var d = new JsonObject();
        foreach (var kv in Detail)
        {
            if (d.Count >= MaxDetail) break;
            if (kv.Key.Length > 0 && Clip(kv.Value, 200) is { } v) d[Clip(kv.Key, 48)!] = v;
        }
        if (d.Count > 0) o["detail"] = d;
        if (LastRunAt is { } a) o["lastRunAt"] = Utc(a);
        if (LastOkAt is { } b) o["lastOkAt"] = Utc(b);
        if (NextRunAt is { } c) o["nextRunAt"] = Utc(c);
        if (Clip(Error, 300) is { } e) o["error"] = e;
        if (ConsecutiveFailures is { } f) o["consecutiveFailures"] = Math.Max(0, f);
        if (Progress is { } p && double.IsFinite(p)) o["progress"] = Math.Clamp(p, 0d, 1d);
        if (Log.Count > 0)
        {
            var arr = new JsonArray();
            foreach (var l in Log.Skip(Math.Max(0, Log.Count - MaxLogLines)))
                arr.Add(new JsonObject { ["at"] = Utc(l.At), ["level"] = l.Level is "info" or "warn" or "err" or "debug" ? l.Level : "info", ["msg"] = Clip(l.Msg, 300) ?? "" });
            o["log"] = arr;
        }
        if (Actions.Count > 0)
        {
            var arr = new JsonArray();
            foreach (var a2 in Actions.Take(MaxActions))
                arr.Add(new JsonObject { ["id"] = a2.Id, ["label"] = Clip(a2.Label, 48) ?? a2.Id, ["danger"] = a2.Danger });
            o["actions"] = arr;
        }
        o["staleAfterSec"] = Math.Clamp(StaleAfterSec, 10, 86400);
        return o;
    }

    /// <summary>reports 객체(키 → 보고)로 묶는다. 하트비트 meta = { reports: ... }.</summary>
    public static JsonObject ToReportsObject(IEnumerable<KeyValuePair<string, NodeReport>> reports)
    {
        var o = new JsonObject();
        foreach (var kv in reports) o[kv.Key] = kv.Value.ToJson();
        return o;
    }

    /// <summary>보고 키: 영소문자·숫자·: _ - . 만, 48자까지(서버 규칙). 플러그인 id가 낯설어도 안전하게.</summary>
    public static string Key(string role, string? kind = null)
    {
        var raw = kind is null ? role : role + ":" + kind;
        var clean = new string(raw.ToLowerInvariant().Select(ch => char.IsAsciiLetterOrDigit(ch) || ch is ':' or '_' or '-' or '.' ? ch : '-').ToArray());
        return clean.Length > 48 ? clean[..48] : clean;
    }

    public static bool IsTone(string? t) => t is ReportTone.Ok or ReportTone.Info or ReportTone.Warn or ReportTone.Err or ReportTone.Idle or ReportTone.Off;

    static string Utc(DateTimeOffset t) => t.UtcDateTime.ToString("yyyy-MM-ddTHH:mm:ss'Z'", CultureInfo.InvariantCulture);

    static string? Clip(string? s, int max)
    {
        s = s?.Trim();
        if (string.IsNullOrEmpty(s)) return null;
        return s.Length > max ? s[..max] : s;
    }
}

/// <summary>최근 로그 줄(최대 20) 링 버퍼. 여러 스레드에서 쓴다.</summary>
public sealed class ReportLog(int capacity = NodeReport.MaxLogLines)
{
    readonly Queue<ReportLogLine> _q = new();
    readonly object _lock = new();

    public void Add(string level, string msg, DateTimeOffset? at = null)
    {
        lock (_lock)
        {
            _q.Enqueue(new ReportLogLine(at ?? DateTimeOffset.UtcNow, level, msg));
            while (_q.Count > capacity) _q.Dequeue();
        }
    }

    public List<ReportLogLine> Snapshot() { lock (_lock) return [.. _q]; }

    /// <summary>로그 문장에서 수준을 짐작한다(실패·오류·예외 → err, 건너뜀·꺼 → warn).</summary>
    public static string GuessLevel(string msg) =>
        msg.Contains("실패") || msg.Contains("오류") || msg.Contains("예외") ? "err"
        : msg.Contains("건너뜀") || msg.Contains("꺼져") || msg.Contains("끕니다") ? "warn" : "info";
}
