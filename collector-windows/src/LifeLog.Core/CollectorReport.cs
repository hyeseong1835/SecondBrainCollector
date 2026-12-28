using System.Text.Json;

namespace LifeLog.Core;

public sealed record PluginState(
    string Id, string Version, bool Enabled, bool Running, bool DisabledByFailures, int Failures,
    string? LastError, DateTimeOffset? LastErrorAt);

/// <summary>
/// 수집기 프로세스가 15초마다 collector-report.json에 쓰는 상태. 하트비트는 데스크톱이 보내므로(수집기는 하트비트를 보내지 않는다)
/// 데스크톱이 이 파일을 읽어 <see cref="CollectorReports.Build"/>로 보고를 만든다.
/// </summary>
public sealed class CollectorSnapshot
{
    /// <summary>starting | running | stopping | error | nosetup</summary>
    public string Phase { get; set; } = "running";
    public string Status { get; set; } = "";
    public int Pid { get; set; }
    public DateTimeOffset StartedAt { get; set; }
    public DateTimeOffset WrittenAt { get; set; }
    public string? Version { get; set; }
    public string? Commit { get; set; }
    public string? Device { get; set; }
    public bool Api { get; set; }
    public long QueueCount { get; set; }
    public DateTimeOffset? LastUploadAt { get; set; }
    public int UploadFailures { get; set; }
    public string? UploadError { get; set; }
    public int SourceCount { get; set; }
    /// <summary>호스트가 통째로 실패해 다시 시도 중인 횟수(Program의 재시도 루프)</summary>
    public int HostFailures { get; set; }
    public string? Error { get; set; }
    public List<PluginState> Plugins { get; set; } = [];
    public List<ReportLogLine> Log { get; set; } = [];
}

public static class CollectorReportFile
{
    public const string FileName = "collector-report.json";
    static readonly JsonSerializerOptions Opts = new() { WriteIndented = false };

    public static string Path => System.IO.Path.Combine(Config.CollectorDir, FileName);

    public static void Write(CollectorSnapshot s, string? path = null)
    {
        s.WrittenAt = DateTimeOffset.UtcNow;
        try { LocalPaths.WriteTextAtomic(path ?? Path, JsonSerializer.Serialize(s, Opts)); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { /* 상태 파일 실패가 수집을 막지 않는다 */ }
    }

    public static CollectorSnapshot? Read(string? path = null)
    {
        try
        {
            var text = LocalPaths.ReadText(path ?? Path);
            return text is null ? null : JsonSerializer.Deserialize<CollectorSnapshot>(text, Opts);
        }
        catch (Exception e) when (e is JsonException or IOException or UnauthorizedAccessException) { return null; }
    }
}

/// <summary>수집기 상태 → 보고(키 collector, 문제 있는 플러그인은 collector:&lt;플러그인 id&gt;).</summary>
public static class CollectorReports
{
    public const string ActionReload = "collector_reload";
    public const string ActionStart = "collector_start";
    /// <summary>수집기가 이만큼 상태 파일을 안 쓰면 응답 없음(쓰는 주기 15초)</summary>
    public static readonly TimeSpan StaleFile = TimeSpan.FromSeconds(90);
    public static readonly TimeSpan PluginErrorWindow = TimeSpan.FromMinutes(10);
    public const int QueueInfo = 50, QueueWarn = 500, QueueErr = 5000, FailWarn = 1, FailErr = 5;

    public static Dictionary<string, NodeReport> Build(CollectorSnapshot? s, bool running, bool installed, DateTimeOffset now)
    {
        var res = new Dictionary<string, NodeReport>();
        const string K = "collector";
        if (!installed)
        {
            res[K] = new NodeReport { State = "not_installed", Label = "미설치", Tone = ReportTone.Off, Summary = "이 기기에 수집기가 설치되어 있지 않습니다", StaleAfterSec = 180 };
            return res;
        }
        if (!running)
        {
            res[K] = new NodeReport
            {
                State = "stopped", Label = "꺼짐", Tone = ReportTone.Err,
                Summary = "수집기가 꺼져 있습니다" + (s is null ? "" : $" · 마지막 기록 {Clock(s.WrittenAt)}"),
                LastRunAt = s?.WrittenAt, LastOkAt = s?.LastUploadAt,
                Detail = new() { ["큐 대기"] = s is null ? "-" : s.QueueCount + "건" },
                Log = s?.Log ?? [],
                Actions = [new ReportAction(ActionStart, "수집기 켜기")],
                StaleAfterSec = 180,
            };
            return res;
        }
        if (s is null || now - s.WrittenAt > StaleFile)
        {
            res[K] = new NodeReport
            {
                State = "unresponsive", Label = "응답 없음", Tone = ReportTone.Warn,
                Summary = s is null ? "수집기는 떠 있지만 상태 파일이 없습니다" : $"수집기 상태가 {Clock(s.WrittenAt)} 이후 갱신되지 않습니다",
                LastRunAt = s?.WrittenAt, LastOkAt = s?.LastUploadAt, Log = s?.Log ?? [],
                Actions = [new ReportAction(ActionReload, "플러그인 다시 읽기")],
                StaleAfterSec = 180,
            };
            return res;
        }

        var detail = new Dictionary<string, string>
        {
            ["기기"] = s.Device ?? "-",
            ["연결"] = s.Api ? "API" : "DB 직접",
            ["큐 대기"] = s.QueueCount + "건",
            ["마지막 업로드"] = s.LastUploadAt is { } u ? Clock(u) : "-",
            ["소스"] = s.SourceCount + "개",
            ["PID"] = s.Pid.ToString(),
            ["시작"] = Clock(s.StartedAt),
        };
        if (s.Version is { Length: > 0 }) detail["버전"] = s.Version;

        var plugins = new List<(PluginState P, NodeReport R)>();
        foreach (var p in s.Plugins)
            if (PluginReport(p, now) is { } r) plugins.Add((p, r));
        var on = s.Plugins.Count(p => p.Enabled && !p.DisabledByFailures);
        detail["플러그인"] = $"{on}/{s.Plugins.Count} 켜짐";
        var bad = plugins.Count(x => x.R.Tone is ReportTone.Warn or ReportTone.Err);

        string state, label, tone, summary;
        string? error = null;
        switch (s.Phase)
        {
            case "error" or "nosetup":
                state = s.Phase; label = s.Phase == "nosetup" ? "설정 없음" : "오류"; tone = ReportTone.Err;
                error = s.Error ?? s.Status; summary = s.Status;
                break;
            case "stopping":
                state = "stopping"; label = "종료 중"; tone = ReportTone.Idle; summary = "수집기를 끄는 중입니다";
                break;
            case "starting":
                state = "starting"; label = "시작 중"; tone = ReportTone.Info; summary = "수집기를 시작하는 중입니다";
                break;
            default:
                if (s.UploadFailures >= FailErr || s.QueueCount >= QueueErr)
                { state = "upload_blocked"; label = "전송 막힘"; tone = ReportTone.Err; error = s.UploadError; }
                else if (s.UploadFailures >= FailWarn || s.QueueCount >= QueueWarn)
                { state = "upload_delayed"; label = "전송 지연"; tone = ReportTone.Warn; error = s.UploadError; }
                else if (bad > 0)
                { state = "plugin_problem"; label = "수집 중 · 플러그인 문제"; tone = ReportTone.Warn; }
                else if (s.QueueCount >= QueueInfo)
                { state = "uploading"; label = "전송 중"; tone = ReportTone.Info; }
                else
                { state = "collecting"; label = "수집 중"; tone = ReportTone.Ok; }
                summary = $"{label} · 플러그인 {on}개 · 큐 {s.QueueCount}건" + (s.LastUploadAt is { } lu ? $" · 마지막 업로드 {Clock(lu)}" : "")
                          + (bad > 0 ? $" · 문제 {bad}개" : "");
                break;
        }
        res[K] = new NodeReport
        {
            State = state, Label = label, Tone = tone, Summary = summary, Detail = detail,
            LastRunAt = s.WrittenAt, LastOkAt = s.LastUploadAt,
            Error = error, ConsecutiveFailures = Math.Max(s.UploadFailures, s.HostFailures),
            Log = s.Log,
            Actions = s.Phase == "running" ? [new ReportAction(ActionReload, "플러그인 다시 읽기")] : [],
            StaleAfterSec = 180,
        };
        foreach (var (p, r) in plugins) res[NodeReport.Key("collector", p.Id)] = r;
        return res;
    }

    /// <summary>문제가 있거나 꺼진 플러그인만 보고한다. 멀쩡한 것은 null(보고 수·크기 절약).</summary>
    static NodeReport? PluginReport(PluginState p, DateTimeOffset now)
    {
        if (p.DisabledByFailures)
            return new NodeReport { State = "disabled_by_failures", Label = "연속 실패로 꺼짐", Tone = ReportTone.Err, Summary = $"{p.Id}: {p.LastError ?? "핸들러가 연속으로 실패해 이 기기에서 껐습니다"}", Error = p.LastError, ConsecutiveFailures = p.Failures, LastRunAt = p.LastErrorAt, StaleAfterSec = 180 };
        if (!p.Enabled)
            return new NodeReport { State = "off", Label = "꺼짐", Tone = ReportTone.Off, Summary = $"{p.Id} {p.Version}: 이 기기에서 꺼져 있습니다(권한 미허용이거나 끔)", StaleAfterSec = 180 };
        if (p.LastError is not null && p.LastErrorAt is { } at && now - at <= PluginErrorWindow)
            return new NodeReport { State = "error", Label = "오류", Tone = ReportTone.Warn, Summary = $"{p.Id}: {p.LastError}", Error = p.LastError, ConsecutiveFailures = p.Failures, LastRunAt = at, StaleAfterSec = 180 };
        return null;
    }

    static string Clock(DateTimeOffset t) => t.ToLocalTime().ToString("HH:mm:ss");
}
