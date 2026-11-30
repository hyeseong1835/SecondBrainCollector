using Xunit;
using LifeLog.Core;

namespace LifeLog.Core.Tests;

/// <summary>
/// 열린 구간이 아닌 id로 close·update를 불러도 예외 없이 건너뛴다(2026-11-30).
/// 예외를 내면 플러그인이 같은 id로 계속 실패하다 연속 실패로 꺼진다(2026-11-18 win-window).
/// </summary>
public class SpanManagerTests : IDisposable
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "sb-span-" + Guid.NewGuid().ToString("N"));
    private readonly Queue _q;
    private readonly Manifest _m;

    public SpanManagerTests()
    {
        Directory.CreateDirectory(_dir);
        _q = new Queue(Path.Combine(_dir, "queue.db"));
        var path = Path.Combine(_dir, "manifest.json");
        File.WriteAllText(path, """
            { "type": "collector", "id": "t", "version": "1.0.0", "name": "t", "min_host_version": 1,
              "runtimes": { "js": "main.js" },
              "outputs": [ { "name": "w", "kind": "span", "schema_version": 1, "columns": { "app": "text" }, "identity": ["app"] } ] }
            """);
        _m = Manifest.Load(path);
    }

    public void Dispose()
    {
        _q.Dispose();
        Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
        try { Directory.Delete(_dir, true); } catch (IOException) { }
    }

    static DateTimeOffset At(int min) => new(2026, 11, 30, 9, min, 0, TimeSpan.FromHours(9));

    [Fact]
    public void Close_twice_is_noop_second_time()
    {
        var s = new SpanManager(_q, "laptop");
        var id = s.Open(_m, _m.FindOutput("w")!, At(0), new() { ["app"] = "a" });
        var before = _q.Count();

        Assert.True(s.Close(id, At(1)));
        var afterFirst = _q.Count();
        Assert.False(s.Close(id, At(2)));
        Assert.Equal(afterFirst, _q.Count());
        Assert.True(afterFirst >= before);
        Assert.Equal(0, s.OpenCount);
    }

    [Fact]
    public void Update_unknown_is_noop()
    {
        var s = new SpanManager(_q, "laptop");
        var before = _q.Count();
        Assert.False(s.Update(Guid.NewGuid(), At(0), new Dictionary<string, object?> { ["app"] = "x" }));
        Assert.Equal(before, _q.Count());
    }
}
