using LifeLog.Core;
using Microsoft.Data.Sqlite;
using Xunit;

namespace LifeLog.Core.Tests;

public sealed class EdgeHistoryTests
{
    [Fact]
    public void ChromiumTime_roundtrips_utc()
    {
        var now = new DateTimeOffset(2026, 12, 21, 9, 30, 0, TimeSpan.Zero);
        var us = EdgeHistoryRules.ToChromiumTime(now);
        var back = EdgeHistoryRules.FromChromiumTime(us);
        Assert.Equal(now, back);
    }

    [Fact]
    public void DecodeTransition_masks_flags()
    {
        Assert.Equal("typed", EdgeHistoryRules.DecodeTransition(1 | 0x20000000L));
        Assert.Equal("link", EdgeHistoryRules.DecodeTransition(0 | 0x01000000L));
        Assert.Equal("auto_subframe", EdgeHistoryRules.DecodeTransition(3));
        Assert.Equal("reload", EdgeHistoryRules.DecodeTransition(8));
    }

    [Fact]
    public void SanitizeUrl_masks_sensitive_params_and_preserves_useful_ones()
    {
        var yt = EdgeHistoryRules.SanitizeUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=42s");
        Assert.NotNull(yt);
        Assert.Equal("www.youtube.com", yt.Value.Domain);
        Assert.Contains("v=dQw4w9WgXcQ", yt.Value.Url);
        Assert.Contains("t=42s", yt.Value.Url);

        var oauth = EdgeHistoryRules.SanitizeUrl("https://example.com/callback?code=secret123&api_key=abc&state=xyz&page=2#access_token=jwt999");
        Assert.NotNull(oauth);
        Assert.Contains("code=***", oauth.Value.Url);
        Assert.Contains("api_key=***", oauth.Value.Url);
        Assert.Contains("state=***", oauth.Value.Url);
        Assert.Contains("page=2", oauth.Value.Url);
        Assert.DoesNotContain("secret123", oauth.Value.Url);
        Assert.DoesNotContain("jwt999", oauth.Value.Url);

        Assert.Null(EdgeHistoryRules.SanitizeUrl("edge://settings/privacy"));
        Assert.Null(EdgeHistoryRules.SanitizeUrl("chrome://extensions"));
        Assert.Null(EdgeHistoryRules.SanitizeUrl("file:///C:/secret.txt"));
    }

    [Fact]
    public void ReadVisitsSince_copies_locked_db_filters_subframes_and_sanitizes()
    {
        var dir = Path.Combine(Path.GetTempPath(), "sb-edge-test-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(dir);
        var dbPath = Path.Combine(dir, "History");
        try
        {
            var t1 = EdgeHistoryRules.ToChromiumTime(new DateTimeOffset(2026, 12, 21, 8, 0, 0, TimeSpan.Zero));
            var t2 = EdgeHistoryRules.ToChromiumTime(new DateTimeOffset(2026, 12, 21, 8, 5, 0, TimeSpan.Zero));
            var t3 = EdgeHistoryRules.ToChromiumTime(new DateTimeOffset(2026, 12, 21, 8, 10, 0, TimeSpan.Zero));
            var t4 = EdgeHistoryRules.ToChromiumTime(new DateTimeOffset(2026, 12, 21, 8, 15, 0, TimeSpan.Zero));

            using (var setup = new SqliteConnection($"Data Source={dbPath};Pooling=False"))
            {
                setup.Open();
                using var cmd = setup.CreateCommand();
                cmd.CommandText = """
                    CREATE TABLE urls (id INTEGER PRIMARY KEY, url TEXT, title TEXT);
                    CREATE TABLE visits (id INTEGER PRIMARY KEY, url INTEGER, visit_time INTEGER, transition INTEGER, visit_duration INTEGER);
                    INSERT INTO urls VALUES (1, 'https://www.youtube.com/watch?v=abc123&token=mysecret', 'Demo Video');
                    INSERT INTO urls VALUES (2, 'https://ads.example.com/frame', 'Ad');
                    INSERT INTO urls VALUES (3, 'edge://history', 'History');
                    INSERT INTO urls VALUES (4, 'https://learn.microsoft.com/dotnet?tab=csharp', 'Dotnet Docs');
                    INSERT INTO visits VALUES (10, 1, $t1, 1, 12000000);
                    INSERT INTO visits VALUES (11, 2, $t2, 3, 5000000);
                    INSERT INTO visits VALUES (12, 3, $t3, 1, 1000000);
                    INSERT INTO visits VALUES (13, 4, $t4, 0, 30000000);
                    """;
                cmd.Parameters.AddWithValue("$t1", t1);
                cmd.Parameters.AddWithValue("$t2", t2);
                cmd.Parameters.AddWithValue("$t3", t3);
                cmd.Parameters.AddWithValue("$t4", t4);
                cmd.ExecuteNonQuery();
            }

            // 브라우저처럼 DB 파일에 쓰기 연결을 열어 둔 상태에서 스냅샷 읽기 확인
            using var lockConn = new SqliteConnection($"Data Source={dbPath};Pooling=False");
            lockConn.Open();
            using var tx = lockConn.BeginTransaction();

            var rows = EdgeHistoryRules.ReadVisitsSince(dbPath, t1 - 1);
            Assert.Equal(2, rows.Count);
            Assert.Equal(10, rows[0].VisitId);
            Assert.Contains("v=abc123", rows[0].Url);
            Assert.Contains("token=***", rows[0].Url);
            Assert.DoesNotContain("mysecret", rows[0].Url);
            Assert.Equal("typed", rows[0].Transition);
            Assert.Equal(12_000, rows[0].DurationMs);

            Assert.Equal(13, rows[1].VisitId);
            Assert.Equal("learn.microsoft.com", rows[1].Domain);
            Assert.Equal("Dotnet Docs", rows[1].Title);
            Assert.Equal("link", rows[1].Transition);

            tx.Rollback();
        }
        finally
        {
            try { Directory.Delete(dir, recursive: true); } catch { }
        }
    }
}
