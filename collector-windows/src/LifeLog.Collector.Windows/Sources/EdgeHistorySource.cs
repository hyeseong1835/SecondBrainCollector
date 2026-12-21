using LifeLog.Core;
using Microsoft.Data.Sqlite;

namespace LifeLog.Collector.Windows.Sources;

/// <summary>
/// Microsoft Edge 방문 기록 SQLite 수집 소스(id: "edge_history").
/// Default 및 Profile * 프로필의 잠긴 History 파일을 임시 복사해 읽기 전용으로 증분 조회한다.
/// </summary>
public sealed class EdgeHistorySource : ISource
{
    public string Id => "edge_history";

    private readonly Action<string> _log;
    private readonly string _userDataDir;
    private readonly Dictionary<string, long> _cursors = new(StringComparer.OrdinalIgnoreCase);
    private System.Threading.Timer? _timer;
    private Action<Dictionary<string, object?>>? _emit;
    private int _scanning;
    private bool _warned;

    public EdgeHistorySource(Action<string> log, string? userDataDir = null)
    {
        _log = log;
        _userDataDir = userDataDir ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "Microsoft", "Edge", "User Data");
    }

    public void Start(Action<Dictionary<string, object?>> emit)
    {
        _emit = emit;
        _timer = new System.Threading.Timer(_ => ScanSafe(), null, TimeSpan.FromSeconds(5), TimeSpan.FromSeconds(60));
    }

    public void Dispose() => _timer?.Dispose();

    void ScanSafe()
    {
        if (Interlocked.CompareExchange(ref _scanning, 1, 0) != 0) return;
        try
        {
            Scan();
        }
        catch (Exception ex)
        {
            if (!_warned)
            {
                _log($"[edge_history] 스캔 실패(다음 주기 재시도): {ex.Message}");
                _warned = true;
            }
        }
        finally
        {
            Interlocked.Exchange(ref _scanning, 0);
        }
    }

    void Scan()
    {
        var emit = _emit;
        if (emit is null || !Directory.Exists(_userDataDir)) return;

        foreach (var profileDir in EnumerateProfiles(_userDataDir))
        {
            var profile = Path.GetFileName(profileDir);
            var historyPath = Path.Combine(profileDir, "History");
            if (!File.Exists(historyPath)) continue;

            if (!_cursors.TryGetValue(profile, out var sinceUs))
            {
                sinceUs = EdgeHistoryRules.ToChromiumTime(DateTimeOffset.UtcNow.AddHours(-24));
                _cursors[profile] = sinceUs;
            }

            List<EdgeVisitRow> rows;
            try
            {
                rows = EdgeHistoryRules.ReadVisitsSince(historyPath, sinceUs, 500);
                _warned = false;
            }
            catch (Exception ex) when (ex is SqliteException or IOException or UnauthorizedAccessException)
            {
                if (!_warned)
                {
                    _log($"[edge_history] {profile} 읽기 지연(다음 주기 재시도): {ex.Message}");
                    _warned = true;
                }
                continue;
            }

            var maxSeen = sinceUs;
            foreach (var row in rows)
            {
                if (row.VisitTimeUs > maxSeen) maxSeen = row.VisitTimeUs;
                emit(new Dictionary<string, object?>
                {
                    ["time"] = row.VisitTimeUtc.ToString("O"),
                    ["url"] = row.Url,
                    ["domain"] = row.Domain,
                    ["title"] = row.Title,
                    ["profile"] = profile,
                    ["visit_id"] = row.VisitId,
                    ["visit_time_us"] = row.VisitTimeUs,
                    ["transition"] = row.Transition,
                    ["duration_ms"] = row.DurationMs,
                });
            }
            _cursors[profile] = maxSeen;
        }
    }

    static IEnumerable<string> EnumerateProfiles(string userDataDir)
    {
        var def = Path.Combine(userDataDir, "Default");
        if (Directory.Exists(def)) yield return def;

        foreach (var dir in Directory.GetDirectories(userDataDir, "Profile *"))
            yield return dir;
    }
}
