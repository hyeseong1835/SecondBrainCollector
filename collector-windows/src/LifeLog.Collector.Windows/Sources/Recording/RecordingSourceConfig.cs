using System.Text.Json;
using LifeLog.Core;

namespace LifeLog.Collector.Windows.Sources.Recording;

public sealed record PcAppCallRule(string Id, string Label, string[] Processes, string DenoiseHint = "auto");

/// <summary>
/// 녹음 출처(Recording Source) 런타임 설정 모델.
/// 재빌드 없이 캡처 방식(discord: bot | process_loopback | device_loopback, pc_app_call: process_loopback | device_loopback)
/// 및 잡음 제거 힌트 정책(auto | always | never)을 전환한다.
/// </summary>
public sealed class RecordingSourceConfig
{
    public const string ModeBot = "bot";
    public const string ModeProcessLoopback = "process_loopback";
    public const string ModeDeviceLoopback = "device_loopback";

    public string DiscordCaptureMode { get; set; } = ModeBot;
    public string DiscordFallbackMode { get; set; } = ModeProcessLoopback;
    public string DiscordDenoiseHint { get; set; } = "auto";
    public string[] DiscordProcesses { get; set; } = ["Discord", "DiscordPTB", "DiscordCanary"];
    public bool PcAppCallEnabled { get; set; }
    public PcAppCallRule[] PcAppRules { get; set; } =
    [
        new("kakaotalk", "카카오톡", ["KakaoTalk"], "auto"),
        new("zoom", "Zoom", ["Zoom"], "auto"),
        new("teams", "Teams", ["ms-teams", "Teams"], "auto"),
    ];

    static readonly object Gate = new();
    static RecordingSourceConfig _current = new();
    static long _version;

    public static long Version => Interlocked.Read(ref _version);
    public static RecordingSourceConfig Current { get { lock (Gate) return _current; } }

    public static string LocalPath => Path.Combine(Config.CollectorDir, "recording-sources.json");

    public static void Apply(RecordingSourceConfig next)
    {
        lock (Gate) _current = next;
        Interlocked.Increment(ref _version);
    }

    public static RecordingSourceConfig LoadFromDisk()
    {
        try
        {
            if (File.Exists(LocalPath))
            {
                var parsed = JsonSerializer.Deserialize<RecordingSourceConfig>(
                    File.ReadAllText(LocalPath),
                    new JsonSerializerOptions { PropertyNameCaseInsensitive = true });
                if (parsed is not null)
                {
                    Apply(parsed);
                    return parsed;
                }
            }
        }
        catch { }
        return Current;
    }

    public static bool ComputeNeedsDenoise(string hint, double meanDb, double floorDb)
    {
        var h = (hint ?? "auto").Trim().ToLowerInvariant();
        if (h == "always") return true;
        if (h == "never") return false;
        // auto: 소음 바닥이 높거나(>= -38dBFS) 평균-바닥 SNR이 12dB 미만이면 잡음 제거 필요 표시
        var snr = meanDb - floorDb;
        return floorDb >= -38.0 || snr < 12.0;
    }
}
