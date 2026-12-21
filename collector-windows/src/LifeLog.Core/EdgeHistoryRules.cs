using Microsoft.Data.Sqlite;

namespace LifeLog.Core;

public sealed record EdgeVisitRow(
    long VisitId,
    long VisitTimeUs,
    DateTimeOffset VisitTimeUtc,
    string Url,
    string Domain,
    string Title,
    string Transition,
    long DurationMs);

/// <summary>
/// Microsoft Edge History SQLite 읽기·URL 민감 파라미터 마스킹 순수 규칙.
/// 잠긴 원본 History 파일을 임시 폴더에 복사한 뒤 읽기 전용으로 조회한다.
/// </summary>
public static class EdgeHistoryRules
{
    public const long ChromiumEpochOffsetMs = 11_644_473_600_000L;

    private static readonly HashSet<string> SensitiveKeys = new(StringComparer.OrdinalIgnoreCase)
    {
        "token", "access_token", "refresh_token", "id_token",
        "key", "api_key", "apikey", "code", "auth", "secret",
        "password", "passwd", "pwd", "session", "sessionid", "sid",
        "sig", "signature", "jwt", "credential", "oauth", "nonce",
        "state", "csrf", "xsrf", "ticket", "email", "phone",
    };

    private static readonly string[] SensitiveSuffixes =
    [
        "_token", "_key", "_secret", "_auth",
        "-token", "-key", "-secret",
    ];

    private static readonly string[] SensitiveFragmentMarkers =
    [
        "token=", "access_token=", "id_token=", "code=", "key=", "secret=",
    ];

    public static DateTimeOffset FromChromiumTime(long microseconds)
    {
        var unixMs = (microseconds / 1000L) - ChromiumEpochOffsetMs;
        var minMs = DateTimeOffset.UnixEpoch.AddYears(-200).ToUnixTimeMilliseconds();
        var maxMs = DateTimeOffset.UnixEpoch.AddYears(200).ToUnixTimeMilliseconds();
        if (unixMs < minMs) unixMs = minMs;
        if (unixMs > maxMs) unixMs = maxMs;
        return DateTimeOffset.FromUnixTimeMilliseconds(unixMs);
    }

    public static long ToChromiumTime(DateTimeOffset utc) =>
        (utc.ToUnixTimeMilliseconds() + ChromiumEpochOffsetMs) * 1000L;

    public static string DecodeTransition(long rawTransition) => (rawTransition & 0xFF) switch
    {
        0 => "link",
        1 => "typed",
        2 => "auto_bookmark",
        3 => "auto_subframe",
        4 => "manual_subframe",
        5 => "generated",
        6 => "auto_toplevel",
        7 => "form_submit",
        8 => "reload",
        9 => "keyword",
        10 => "keyword_generated",
        _ => "other",
    };

    public static bool IsSensitiveKey(string key)
    {
        if (string.IsNullOrWhiteSpace(key)) return false;
        if (SensitiveKeys.Contains(key)) return true;
        foreach (var suffix in SensitiveSuffixes)
        {
            if (key.EndsWith(suffix, StringComparison.OrdinalIgnoreCase)) return true;
        }
        return false;
    }

    /// <summary>
    /// http/https URL만 허용하고 민감한 쿼리 파라미터·프래그먼트를 ***로 마스킹한다.
    /// 내부 스킴(edge://, chrome://, file:// 등)이면 null을 돌려준다.
    /// </summary>
    public static (string Url, string Domain)? SanitizeUrl(string? rawUrl)
    {
        if (string.IsNullOrWhiteSpace(rawUrl)) return null;
        if (!Uri.TryCreate(rawUrl.Trim(), UriKind.Absolute, out var uri)) return null;
        if (uri.Scheme is not ("http" or "https")) return null;
        if (string.IsNullOrWhiteSpace(uri.Host)) return null;

        var domain = uri.Host.ToLowerInvariant();
        var builder = new UriBuilder(uri);

        if (!string.IsNullOrEmpty(builder.Query))
        {
            var q = builder.Query.TrimStart('?');
            var parts = q.Split('&', StringSplitOptions.RemoveEmptyEntries);
            for (var i = 0; i < parts.Length; i++)
            {
                var eq = parts[i].IndexOf('=');
                if (eq <= 0) continue;
                var rawKey = parts[i][..eq];
                string decodedKey;
                try { decodedKey = Uri.UnescapeDataString(rawKey.Replace('+', ' ')); }
                catch (UriFormatException) { decodedKey = rawKey; }

                if (IsSensitiveKey(decodedKey))
                    parts[i] = $"{rawKey}=***";
            }
            builder.Query = string.Join('&', parts);
        }

        if (!string.IsNullOrEmpty(builder.Fragment))
        {
            var frag = builder.Fragment.TrimStart('#');
            foreach (var marker in SensitiveFragmentMarkers)
            {
                if (frag.Contains(marker, StringComparison.OrdinalIgnoreCase))
                {
                    builder.Fragment = "";
                    break;
                }
            }
        }

        return (builder.Uri.AbsoluteUri, domain);
    }

    /// <summary>
    /// 잠긴 Edge History SQLite 파일을 임시 폴더로 복사한 뒤 sinceVisitTimeUs 이후 방문을 읽는다.
    /// auto_subframe 및 비-http(s) 내부 페이지는 제외한다.
    /// </summary>
    public static List<EdgeVisitRow> ReadVisitsSince(string historyDbPath, long sinceVisitTimeUs, int maxRows = 500)
    {
        if (!File.Exists(historyDbPath)) return [];

        var tempDir = Path.Combine(Path.GetTempPath(), "sb-edge-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(tempDir);
        try
        {
            var tmpDb = Path.Combine(tempDir, "History");
            CopyShared(historyDbPath, tmpDb);
            if (File.Exists(historyDbPath + "-wal")) CopyShared(historyDbPath + "-wal", tmpDb + "-wal");
            if (File.Exists(historyDbPath + "-shm")) CopyShared(historyDbPath + "-shm", tmpDb + "-shm");

            var results = new List<EdgeVisitRow>();
            var connStr = new SqliteConnectionStringBuilder
            {
                DataSource = tmpDb,
                Mode = SqliteOpenMode.ReadOnly,
                Pooling = false,
            }.ToString();

            using var conn = new SqliteConnection(connStr);
            conn.Open();

            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT v.id, v.visit_time, v.transition, v.visit_duration, u.url, u.title
                  FROM visits v
                  JOIN urls u ON u.id = v.url
                 WHERE v.visit_time > $since
                 ORDER BY v.visit_time ASC, v.id ASC
                 LIMIT $limit
                """;
            cmd.Parameters.AddWithValue("$since", sinceVisitTimeUs);
            cmd.Parameters.AddWithValue("$limit", Math.Clamp(maxRows, 1, 5000));

            using var r = cmd.ExecuteReader();
            while (r.Read())
            {
                var visitId = r.GetInt64(0);
                var visitTimeUs = r.GetInt64(1);
                var rawTransition = r.IsDBNull(2) ? 0L : r.GetInt64(2);
                var durationUs = r.IsDBNull(3) ? 0L : r.GetInt64(3);
                var rawUrl = r.IsDBNull(4) ? "" : r.GetString(4);
                var title = r.IsDBNull(5) ? "" : r.GetString(5);

                var transition = DecodeTransition(rawTransition);
                if (transition == "auto_subframe") continue;

                var sanitized = SanitizeUrl(rawUrl);
                if (sanitized is null) continue;

                results.Add(new EdgeVisitRow(
                    visitId,
                    visitTimeUs,
                    FromChromiumTime(visitTimeUs),
                    sanitized.Value.Url,
                    sanitized.Value.Domain,
                    title.Trim(),
                    transition,
                    Math.Max(0L, durationUs / 1000L)));
            }

            return results;
        }
        finally
        {
            try { Directory.Delete(tempDir, recursive: true); } catch (IOException) { } catch (UnauthorizedAccessException) { }
        }
    }

    static void CopyShared(string source, string dest)
    {
        using var src = new FileStream(source, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete);
        using var dst = new FileStream(dest, FileMode.Create, FileAccess.Write, FileShare.None);
        src.CopyTo(dst);
    }
}
