using LifeLog.Collector.Windows.Sources.Recording;

namespace LifeLog.Collector.Windows.Sources;

/// <summary>
/// PC 앱 통화 공용 녹음 출처(KakaoTalk · Zoom · Teams · 게임 보이스 등).
/// RecordingSourceConfig.PcAppRules에 등록된 프로세스가 실행 중이면 WASAPI Process Loopback으로 격리 캡처한다.
/// 외부 가상 오디오 케이블이나 커널 드라이버 없이 재빌드 없이 설정 변경으로 대상을 추가·변경한다.
/// </summary>
public sealed class PcAppCallSource : ISource
{
    public string Id => "pc_app_call";
    public const string Folder = "pc-app-call";

    private readonly Action<string> _log;
    private Action<Dictionary<string, object?>>? _emit;
    private readonly CancellationTokenSource _cts = new();
    private Thread? _thread;

    public PcAppCallSource(Action<string> log) { _log = log; }

    public void Start(Action<Dictionary<string, object?>> emit)
    {
        _emit = emit;
        _thread = new Thread(Run) { IsBackground = true, Name = "pc-app-call" };
        _thread.Start();
    }

    private void Run()
    {
        string? lastError = null;
        while (!_cts.IsCancellationRequested)
        {
            var cfg = RecordingSourceConfig.Current;
            if (!cfg.PcAppCallEnabled || cfg.PcAppRules.Length == 0)
            {
                _cts.Token.WaitHandle.WaitOne(TimeSpan.FromSeconds(5));
                continue;
            }

            PcAppCallRule? hitRule = null;
            int? hitPid = null;
            foreach (var r in cfg.PcAppRules)
            {
                var pid = ProcessLoopbackCapture.FindTargetProcessId(r.Processes);
                if (pid is { } p)
                {
                    hitRule = r;
                    hitPid = p;
                    break;
                }
            }

            if (hitRule is null || hitPid is null)
            {
                _cts.Token.WaitHandle.WaitOne(TimeSpan.FromSeconds(5));
                continue;
            }

            try
            {
                var ver = RecordingSourceConfig.Version;
                var seg = new Segmenter(Folder, $"pc-app:{hitRule.Id}", row =>
                {
                    row["app_id"] = hitRule.Id;
                    row["app_label"] = hitRule.Label;
                    row["space_type"] = "online";
                    _emit?.Invoke(row);
                }, _log, denoiseHint: hitRule.DenoiseHint);

                ProcessLoopbackCapture.Run(hitPid.Value, seg, $"pc-app:{hitRule.Id}", _log, _cts.Token, () =>
                {
                    if (!RecordingSourceConfig.Current.PcAppCallEnabled) return true;
                    return RecordingSourceConfig.Version != ver;
                });
                lastError = null;
            }
            catch (Exception e)
            {
                if (e.Message != lastError) _log($"[pc-app-call] {e.Message}. 10초 뒤 다시 시도");
                lastError = e.Message;
                _cts.Token.WaitHandle.WaitOne(TimeSpan.FromSeconds(10));
            }
        }
    }

    public void Dispose()
    {
        _cts.Cancel();
        _thread?.Join(TimeSpan.FromSeconds(70));
    }
}
