using System.Text;
using LifeLog.Core;
using Microsoft.Data.Sqlite;

namespace LifeLog.Collector.Windows.Sources;

/// <summary>
/// Antigravity (~/.gemini/antigravity) 로컬 세션 수집 소스(id: "agy_session").
/// conversation_summaries.db(최상위 세션) + annotations/&lt;id&gt;.pbtxt + brain/&lt;id&gt;/.system_generated/logs/transcript.jsonl 을 증분 스캔한다.
/// </summary>
public sealed class AgySessionSource : ISource
{
    public string Id => "agy_session";

    private readonly Action<string> _log;
    private readonly string _rootDir;
    private readonly Dictionary<string, AgyTranscriptAccumulator> _cache = new(StringComparer.OrdinalIgnoreCase);
    private System.Threading.Timer? _timer;
    private Action<Dictionary<string, object?>>? _emit;
    private int _scanning;
    private bool _dbWarned;

    public AgySessionSource(Action<string> log, string? rootDir = null)
    {
        _log = log;
        _rootDir = rootDir ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
            ".gemini",
            "antigravity");
    }

    public void Start(Action<Dictionary<string, object?>> emit)
    {
        _emit = emit;
        _timer = new System.Threading.Timer(_ => ScanSafe(), null, TimeSpan.FromSeconds(2), TimeSpan.FromSeconds(15));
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
            _log($"[agy_session] 스캔 실패: {ex.Message}");
        }
        finally
        {
            Interlocked.Exchange(ref _scanning, 0);
        }
    }

    void Scan()
    {
        var emit = _emit;
        if (emit is null) return;

        var dbPath = Path.Combine(_rootDir, "conversation_summaries.db");
        if (!File.Exists(dbPath)) return;

        List<AgySessionSummaryRow> allRows;
        try
        {
            allRows = ReadSummaryRows(dbPath);
            _dbWarned = false;
        }
        catch (SqliteException ex)
        {
            if (!_dbWarned)
            {
                _log($"[agy_session] SQLite 읽기 지연(다음 주기 재시도): {ex.Message}");
                _dbWarned = true;
            }
            return;
        }

        if (allRows.Count == 0) return;

        var subCounts = new Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        foreach (var r in allRows)
        {
            if (!string.IsNullOrEmpty(r.ParentConversationId))
                subCounts[r.ParentConversationId] = subCounts.GetValueOrDefault(r.ParentConversationId) + 1;
        }

        foreach (var row in allRows)
        {
            if (!string.IsNullOrEmpty(row.ParentConversationId) || row.NestingDepth != 0 || row.StepCount <= 0)
                continue;

            var acc = _cache.GetValueOrDefault(row.ConversationId);
            if (acc is null)
            {
                acc = new AgyTranscriptAccumulator();
                _cache[row.ConversationId] = acc;
            }

            var transcriptPath = Path.Combine(_rootDir, "brain", row.ConversationId, ".system_generated", "logs", "transcript.jsonl");
            if (File.Exists(transcriptPath))
                ReadNewTranscriptLines(transcriptPath, acc);

            DateTimeOffset startUtc;
            DateTimeOffset endUtc;

            if (acc.FirstUtc is { } fu && acc.LastUtc is { } lu)
            {
                startUtc = fu;
                endUtc = lu < fu ? fu : lu;
            }
            else if (AgySessionParser.TryParseTimestamp(row.LastUserInputTime, out var lui))
            {
                startUtc = lui;
                endUtc = AgySessionParser.TryParseTimestamp(row.LastModifiedTime, out var lmt) && lmt >= lui ? lmt : lui;
            }
            else if (AgySessionParser.TryParseTimestamp(row.LastModifiedTime, out var lmt2))
            {
                startUtc = lmt2;
                endUtc = lmt2;
            }
            else
            {
                continue;
            }

            var title = row.Title.Trim();
            if (title.Length == 0)
            {
                var annPath = Path.Combine(_rootDir, "annotations", $"{row.ConversationId}.pbtxt");
                if (File.Exists(annPath))
                {
                    try { title = AgySessionParser.ParseAnnotationTitle(File.ReadAllText(annPath)); }
                    catch (IOException) { }
                }
            }
            if (title.Length > 0)
                AgySessionParser.ExtractTaskSignalsFromText(title, acc.BriefTasks);

            var (cwd, project) = AgySessionParser.DecodeWorkspaceUri(row.WorkspaceUrisJson);
            var summary = AgySessionParser.BuildSummary(title, acc.LastReplyLine, row.Preview);
            var subCount = subCounts.GetValueOrDefault(row.ConversationId);
            var briefCsv = string.Join(",", acc.BriefTasks.Order(StringComparer.OrdinalIgnoreCase));
            var candCsv = string.Join(",", acc.CandidateTasks.Order(StringComparer.OrdinalIgnoreCase));
            var cmdCsv = string.Join(",", acc.CommandTasks.Order(StringComparer.OrdinalIgnoreCase));
            var unlinkCsv = string.Join(",", acc.UnlinkTasks.Order(StringComparer.OrdinalIgnoreCase));

            var fp = $"{startUtc.ToUnixTimeMilliseconds()}|{endUtc.ToUnixTimeMilliseconds()}|{acc.Turns}|{acc.EditedFiles.Count}|{acc.Model}|{title}|{summary}|{acc.InputTokens}|{acc.OutputTokens}|{acc.CacheReadTokens}|{subCount}|{briefCsv}|{candCsv}|{cmdCsv}|{unlinkCsv}";
            if (string.Equals(acc.LastFingerprint, fp, StringComparison.Ordinal))
                continue;

            acc.LastFingerprint = fp;
            emit(new Dictionary<string, object?>
            {
                ["start"] = startUtc,
                ["end"] = endUtc,
                ["session_id"] = row.ConversationId,
                ["title"] = title,
                ["cwd"] = cwd,
                ["project"] = project,
                ["turns"] = acc.Turns,
                ["files_changed"] = acc.EditedFiles.Count,
                ["model"] = acc.Model,
                ["summary"] = summary,
                ["input_tokens"] = acc.InputTokens,
                ["output_tokens"] = acc.OutputTokens,
                ["cache_read_tokens"] = acc.CacheReadTokens,
                ["subagent_count"] = subCount,
                ["brief_tasks"] = briefCsv,
                ["candidate_tasks"] = candCsv,
                ["task_ids"] = cmdCsv,
                ["unlink_tasks"] = unlinkCsv,
            });
        }
    }

    static List<AgySessionSummaryRow> ReadSummaryRows(string dbPath)
    {
        var cs = new SqliteConnectionStringBuilder
        {
            DataSource = dbPath,
            Mode = SqliteOpenMode.ReadOnly,
            Cache = SqliteCacheMode.Shared,
            DefaultTimeout = 5,
        }.ToString();

        var list = new List<AgySessionSummaryRow>();
        using var conn = new SqliteConnection(cs);
        conn.Open();
        using var cmd = conn.CreateCommand();
        cmd.CommandText = """
            SELECT conversation_id, title, preview, step_count, last_modified_time,
                   workspace_uris, source, agent_name, parent_conversation_id,
                   nesting_depth, last_user_input_time
            FROM conversation_summaries
            """;
        using var r = cmd.ExecuteReader();
        while (r.Read())
        {
            list.Add(new AgySessionSummaryRow(
                ConversationId: r.IsDBNull(0) ? "" : r.GetString(0),
                Title: r.IsDBNull(1) ? "" : r.GetString(1),
                Preview: r.IsDBNull(2) ? "" : r.GetString(2),
                StepCount: r.IsDBNull(3) ? 0 : r.GetInt32(3),
                LastModifiedTime: r.IsDBNull(4) ? "" : r.GetString(4),
                WorkspaceUrisJson: r.IsDBNull(5) ? "" : r.GetString(5),
                Source: r.IsDBNull(6) ? "" : r.GetString(6),
                AgentName: r.IsDBNull(7) ? "" : r.GetString(7),
                ParentConversationId: r.IsDBNull(8) ? "" : r.GetString(8),
                NestingDepth: r.IsDBNull(9) ? 0 : r.GetInt32(9),
                LastUserInputTime: r.IsDBNull(10) ? "" : r.GetString(10)));
        }
        return list;
    }

    static void ReadNewTranscriptLines(string path, AgyTranscriptAccumulator acc)
    {
        const int maxRead = 4 * 1024 * 1024;
        using var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
        var len = fs.Length;
        if (len < acc.NextOffset)
        {
            // 파일이 재생성된 경우 처음부터 다시 읽는다
            acc.NextOffset = 0;
            acc.FirstUtc = null;
            acc.LastUtc = null;
            acc.Turns = 0;
            acc.Model = "";
            acc.LastReplyLine = "";
            acc.InputTokens = 0;
            acc.OutputTokens = 0;
            acc.CacheReadTokens = 0;
            acc.EditedFiles.Clear();
            acc.BriefTasks.Clear();
            acc.CandidateTasks.Clear();
            acc.CommandTasks.Clear();
            acc.UnlinkTasks.Clear();
            acc.FirstUserPromptSeen = false;
        }
        if (acc.NextOffset >= len) return;

        while (acc.NextOffset < len)
        {
            fs.Position = acc.NextOffset;
            var toRead = (int)Math.Min(maxRead, len - acc.NextOffset);
            var buf = new byte[toRead];
            var n = 0;
            while (n < toRead)
            {
                var got = fs.Read(buf, n, toRead - n);
                if (got <= 0) break;
                n += got;
            }
            if (n <= 0) break;

            var eof = acc.NextOffset + n >= len;
            if (!eof)
            {
                var cut = Array.LastIndexOf(buf, (byte)'\n', n - 1);
                if (cut < 0) break;
                n = cut + 1;
            }

            acc.NextOffset += n;
            var text = Encoding.UTF8.GetString(buf, 0, n);
            AgySessionParser.ParseTranscriptLines(text.Split('\n'), acc);
        }
    }
}
