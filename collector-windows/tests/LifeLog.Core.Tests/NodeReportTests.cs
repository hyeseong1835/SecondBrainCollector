using System.Text.Json.Nodes;
using Xunit;

namespace LifeLog.Core.Tests;

/// <summary>기기 역할 보고(하트비트 meta.reports) 공용 모델과 수집기 보고 규칙(2026-12-18).</summary>
public class NodeReportTests
{
    static readonly DateTimeOffset Now = new(2026, 12, 18, 6, 0, 0, TimeSpan.Zero);

    static CollectorSnapshot Snap(Action<CollectorSnapshot>? edit = null)
    {
        var s = new CollectorSnapshot
        {
            Phase = "running", Status = "수집 중", Pid = 10, StartedAt = Now.AddHours(-1), WrittenAt = Now.AddSeconds(-5),
            Device = "hs", Api = true, QueueCount = 3, LastUploadAt = Now.AddSeconds(-20), SourceCount = 4,
            Plugins = [new PluginState("win-window", "1.0.0", true, true, false, 0, null, null)],
        };
        edit?.Invoke(s);
        return s;
    }

    [Fact]
    public void ToJson_clips_log_to_last_20_and_keeps_contract_fields()
    {
        var log = Enumerable.Range(0, 30).Select(i => new ReportLogLine(Now, "info", "m" + i)).ToList();
        var o = new NodeReport { State = "x", Label = "라벨", Tone = "err", Summary = "s", Log = log, StaleAfterSec = 1, LastOkAt = Now,
            Actions = [new ReportAction("collector_reload", "다시", true)] }.ToJson();
        var arr = o["log"]!.AsArray();
        Assert.Equal(20, arr.Count);
        Assert.Equal("m10", arr[0]!["msg"]!.GetValue<string>());
        Assert.Equal("m29", arr[19]!["msg"]!.GetValue<string>());
        Assert.Equal("err", o["tone"]!.GetValue<string>());
        Assert.Equal("2026-12-18T06:00:00Z", o["lastOkAt"]!.GetValue<string>());
        Assert.Equal(10, o["staleAfterSec"]!.GetValue<int>());   // 서버 하한
        Assert.True(o["actions"]![0]!["danger"]!.GetValue<bool>());
    }

    [Fact]
    public void ToJson_unknown_tone_becomes_idle_and_long_text_is_clipped()
    {
        var o = new NodeReport { Tone = "purple", Summary = new string('가', 500), Progress = 3 }.ToJson();
        Assert.Equal("idle", o["tone"]!.GetValue<string>());
        Assert.Equal(300, o["summary"]!.GetValue<string>().Length);
        Assert.Equal(1d, o["progress"]!.GetValue<double>());
    }

    [Fact]
    public void Key_is_server_safe()
    {
        Assert.Equal("collector:win-window", NodeReport.Key("collector", "win-window"));
        Assert.Equal("collector:win-x-y", NodeReport.Key("Collector", "Win X Y"));
        Assert.Equal(48, NodeReport.Key("collector", new string('a', 100)).Length);
    }

    [Fact]
    public void ReportLog_keeps_last_20()
    {
        var l = new ReportLog();
        for (var i = 0; i < 25; i++) l.Add("info", "m" + i, Now);
        var s = l.Snapshot();
        Assert.Equal(20, s.Count);
        Assert.Equal("m5", s[0].Msg);
        Assert.Equal("err", ReportLog.GuessLevel("전송 실패, 5초 뒤"));
    }

    [Fact]
    public void Healthy_collector_is_ok_with_reload_action()
    {
        var r = CollectorReports.Build(Snap(), true, true, Now);
        var c = Assert.Single(r).Value;
        Assert.Equal(ReportTone.Ok, c.Tone);
        Assert.Equal("collecting", c.State);
        Assert.Contains(c.Actions, a => a.Id == CollectorReports.ActionReload);
        Assert.Equal("3건", c.Detail["큐 대기"]);
    }

    [Theory]
    [InlineData(60, 0, ReportTone.Info)]
    [InlineData(600, 0, ReportTone.Warn)]
    [InlineData(6000, 0, ReportTone.Err)]
    [InlineData(0, 1, ReportTone.Warn)]
    [InlineData(0, 5, ReportTone.Err)]
    public void Queue_backlog_and_upload_failures_raise_tone(long queue, int failures, string tone)
    {
        var r = CollectorReports.Build(Snap(s => { s.QueueCount = queue; s.UploadFailures = failures; s.UploadError = failures > 0 ? "timeout" : null; }), true, true, Now);
        Assert.Equal(tone, r["collector"].Tone);
        if (failures > 0) Assert.Equal("timeout", r["collector"].Error);
    }

    [Fact]
    public void Plugin_problems_get_their_own_keys_and_warn_the_parent()
    {
        var snap = Snap(s => s.Plugins =
        [
            new("win-window", "1.0.0", true, true, false, 0, null, null),
            new("win-bluetooth", "1.0.0", true, true, false, 2, "boom", Now.AddMinutes(-1)),
            new("win-media", "1.0.0", false, false, false, 0, null, null),
            new("win-input", "1.0.0", false, true, true, 5, "x", Now),
            new("win-old", "1.0.0", true, true, false, 1, "stale", Now.AddHours(-3)),
        ]);
        var r = CollectorReports.Build(snap, true, true, Now);
        Assert.Equal(ReportTone.Warn, r["collector"].Tone);
        Assert.Equal(ReportTone.Warn, r["collector:win-bluetooth"].Tone);
        Assert.Equal(ReportTone.Off, r["collector:win-media"].Tone);
        Assert.Equal(ReportTone.Err, r["collector:win-input"].Tone);
        Assert.DoesNotContain("collector:win-window", r.Keys);   // 멀쩡한 것은 보고하지 않는다
        Assert.DoesNotContain("collector:win-old", r.Keys);      // 오래된 오류는 지나간 일
    }

    [Fact]
    public void Off_process_is_err_with_start_action_and_not_installed_is_off()
    {
        var off = CollectorReports.Build(Snap(), false, true, Now)["collector"];
        Assert.Equal(ReportTone.Err, off.Tone);
        Assert.Equal("stopped", off.State);
        Assert.Contains(off.Actions, a => a.Id == CollectorReports.ActionStart);
        Assert.Equal(ReportTone.Off, CollectorReports.Build(null, false, false, Now)["collector"].Tone);
    }

    [Fact]
    public void Running_but_stale_file_is_unresponsive_warn()
    {
        var r = CollectorReports.Build(Snap(s => s.WrittenAt = Now.AddMinutes(-5)), true, true, Now)["collector"];
        Assert.Equal(ReportTone.Warn, r.Tone);
        Assert.Equal("unresponsive", r.State);
        Assert.Equal(ReportTone.Warn, CollectorReports.Build(null, true, true, Now)["collector"].Tone);
    }

    [Fact]
    public void Host_error_phase_reports_err_with_failures()
    {
        var r = CollectorReports.Build(Snap(s => { s.Phase = "error"; s.Status = "오류 · 30초 뒤 다시"; s.Error = "API 연결 실패"; s.HostFailures = 3; }), true, true, Now)["collector"];
        Assert.Equal(ReportTone.Err, r.Tone);
        Assert.Equal("API 연결 실패", r.Error);
        Assert.Equal(3, r.ConsecutiveFailures);
        Assert.Empty(r.Actions);
    }

    [Fact]
    public void Report_file_round_trips()
    {
        var path = Path.Combine(Path.GetTempPath(), "sb-rep-" + Guid.NewGuid().ToString("N"), CollectorReportFile.FileName);
        try
        {
            CollectorReportFile.Write(Snap(s => s.Log = [new ReportLogLine(Now, "warn", "한 줄")]), path);
            var back = CollectorReportFile.Read(path)!;
            Assert.Equal(3, back.QueueCount);
            Assert.Equal("한 줄", back.Log[0].Msg);
            Assert.Equal("win-window", back.Plugins[0].Id);
            Assert.Null(CollectorReportFile.Read(path + ".none"));
        }
        finally { try { Directory.Delete(Path.GetDirectoryName(path)!, true); } catch { } }
    }

    [Fact]
    public void ToReportsObject_builds_meta_reports()
    {
        var reports = CollectorReports.Build(Snap(), true, true, Now);
        var meta = new JsonObject { ["reports"] = NodeReport.ToReportsObject(reports) };
        Assert.Equal("ok", meta["reports"]!["collector"]!["tone"]!.GetValue<string>());
    }
}
