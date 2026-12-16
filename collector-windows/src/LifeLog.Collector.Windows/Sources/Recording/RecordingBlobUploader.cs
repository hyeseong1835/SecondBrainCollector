using System.Net.Http;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text.Json;
using System.Threading.Channels;
using LifeLog.Core;

namespace LifeLog.Collector.Windows.Sources.Recording;

/// <summary>
/// 노트북 녹음 세그먼트(laptop-mic · discord-output · discord-bot)가 닫힐 때마다
/// /api/blobs?kind=recording&amp;device=&lt;source&gt;&amp;file=&lt;rel&gt;로 자동 업로드·검증(PUT + HEAD 200)하고,
/// 시작 및 5분마다 최근 48시간 미업로드 파일도 보충 스캔한다.
/// </summary>
public sealed class RecordingBlobUploader : IDisposable
{
    public sealed record UploadEntry(string Sha256, long Bytes, string UploadedAt);

    static readonly (string SourceId, string Folder, string Device)[] Targets =
    [
        ("laptop_mic", LaptopMicSource.Folder, "laptop-mic"),
        ("discord_output", DiscordOutputSource.Folder, "discord-output"),
        ("discord_bot", DiscordBotSource.Folder, "discord-bot"),
    ];

    readonly Config _cfg;
    readonly Action<string> _log;
    readonly string _statePath;
    readonly Channel<(string Folder, string Device, string Rel, string? Sha256)> _ch =
        Channel.CreateUnbounded<(string, string, string, string?)>(new UnboundedChannelOptions { SingleReader = true });
    readonly SemaphoreSlim _gate = new(1, 1);
    readonly Dictionary<string, UploadEntry> _state = new(StringComparer.Ordinal);
    bool _stateLoaded;

    public RecordingBlobUploader(Config cfg, Action<string> log)
    {
        _cfg = cfg;
        _log = log;
        _statePath = Path.Combine(Config.CollectorDir, "win_blob_uploads.json");
    }

    public static (string Folder, string Device)? MapSource(string sourceId)
    {
        foreach (var t in Targets)
        {
            if (string.Equals(t.SourceId, sourceId, StringComparison.Ordinal))
                return (t.Folder, t.Device);
        }
        return null;
    }

    public void NotifySegment(string sourceId, string rel, string? sha256 = null)
    {
        var mapped = MapSource(sourceId);
        if (mapped is null || string.IsNullOrWhiteSpace(rel)) return;
        var normRel = rel.Replace('\\', '/').TrimStart('/');
        _ch.Writer.TryWrite((mapped.Value.Folder, mapped.Value.Device, normRel, sha256));
    }

    public async Task RunAsync(CancellationToken ct)
    {
        if (!_cfg.UsesApi) return;
        string apiKey;
        try { apiKey = _cfg.GetApiKey(); }
        catch (Exception ex) { _log($"[blob-upload] API 키를 읽지 못해 비활성화됨: {ex.Message}"); return; }
        if (string.IsNullOrWhiteSpace(apiKey)) return;

        var baseUrl = _cfg.ApiUrl.TrimEnd('/');
        if (!Uri.TryCreate(baseUrl, UriKind.Absolute, out var baseUri))
        {
            _log($"[blob-upload] 잘못된 API 주소: {baseUrl}");
            return;
        }

        using var http = new HttpClient { BaseAddress = baseUri, Timeout = TimeSpan.FromMinutes(10) };
        http.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", apiKey.Trim());

        LoadState();

        var consumer = ConsumeLoopAsync(http, ct);
        var scanner = CatchUpLoopAsync(http, ct);
        await Task.WhenAll(consumer, scanner);
    }

    async Task ConsumeLoopAsync(HttpClient http, CancellationToken ct)
    {
        try
        {
            await foreach (var item in _ch.Reader.ReadAllAsync(ct))
            {
                await UploadWithLockAsync(http, item.Folder, item.Device, item.Rel, item.Sha256, ct);
            }
        }
        catch (OperationCanceledException) { }
    }

    async Task CatchUpLoopAsync(HttpClient http, CancellationToken ct)
    {
        try
        {
            await Task.Delay(TimeSpan.FromSeconds(5), ct);
            while (!ct.IsCancellationRequested)
            {
                await ScanRecentAsync(http, ct);
                await Task.Delay(TimeSpan.FromMinutes(5), ct);
            }
        }
        catch (OperationCanceledException) { }
    }

    async Task ScanRecentAsync(HttpClient http, CancellationToken ct)
    {
        var now = DateTime.UtcNow;
        var cutoff = now.AddHours(-48);
        var minClosedAt = now.AddSeconds(-5);

        foreach (var (_, folder, device) in Targets)
        {
            if (ct.IsCancellationRequested) break;
            var dir = Path.Combine(RecordingPaths.Root, folder);
            if (!Directory.Exists(dir)) continue;

            List<FileInfo> files;
            try
            {
                files = new DirectoryInfo(dir)
                    .EnumerateFiles("*.m4a", SearchOption.AllDirectories)
                    .Where(f => !f.Name.EndsWith(".part", StringComparison.OrdinalIgnoreCase)
                        && f.Length > 0
                        && f.LastWriteTimeUtc >= cutoff
                        && f.LastWriteTimeUtc <= minClosedAt)
                    .OrderByDescending(f => f.LastWriteTimeUtc)
                    .ToList();
            }
            catch { continue; }

            foreach (var f in files)
            {
                if (ct.IsCancellationRequested) break;
                var rel = Path.GetRelativePath(dir, f.FullName).Replace('\\', '/');
                await UploadWithLockAsync(http, folder, device, rel, null, ct);
            }
        }
    }

    async Task UploadWithLockAsync(HttpClient http, string folder, string device, string rel, string? knownSha, CancellationToken ct)
    {
        await _gate.WaitAsync(ct);
        try
        {
            var key = $"{device}/{rel}";
            if (_state.ContainsKey(key)) return;

            var abs = Path.Combine(RecordingPaths.Root, folder, rel.Replace('/', Path.DirectorySeparatorChar));
            var fi = new FileInfo(abs);
            if (!fi.Exists || fi.Length <= 0) return;

            var sha = string.IsNullOrWhiteSpace(knownSha) ? await ComputeSha256Async(abs, ct) : knownSha.Trim().ToLowerInvariant();
            var q = $"/api/blobs?kind=recording" +
                    $"&device={Uri.EscapeDataString(device)}" +
                    $"&file={Uri.EscapeDataString(rel)}" +
                    $"&name={Uri.EscapeDataString(fi.Name)}" +
                    $"&sha256={Uri.EscapeDataString(sha)}";

            await using var fs = File.OpenRead(abs);
            using var content = new StreamContent(fs);
            content.Headers.ContentType = new MediaTypeHeaderValue("audio/mp4");
            using var resp = await http.PutAsync(q, content, ct);
            if (!resp.IsSuccessStatusCode)
            {
                _log($"[blob-upload] 업로드 실패({(int)resp.StatusCode}): {key}");
                return;
            }

            using var headReq = new HttpRequestMessage(HttpMethod.Head, $"/api/blobs/{sha}");
            using var headResp = await http.SendAsync(headReq, ct);
            if (!headResp.IsSuccessStatusCode)
            {
                _log($"[blob-upload] 검증 실패({(int)headResp.StatusCode}): {key}");
                return;
            }

            _state[key] = new UploadEntry(sha, fi.Length, DateTimeOffset.Now.ToString("o"));
            SaveState();
            _log($"[blob-upload] 업로드 완료: {key} ({fi.Length}B)");
        }
        catch (OperationCanceledException) { }
        catch (Exception ex)
        {
            _log($"[blob-upload] 오류({device}/{rel}): {ex.Message}");
        }
        finally
        {
            _gate.Release();
        }
    }

    static async Task<string> ComputeSha256Async(string path, CancellationToken ct)
    {
        await using var fs = File.OpenRead(path);
        var hash = await SHA256.HashDataAsync(fs, ct);
        return Convert.ToHexStringLower(hash);
    }

    void LoadState()
    {
        if (_stateLoaded) return;
        _stateLoaded = true;
        try
        {
            if (!File.Exists(_statePath)) return;
            var raw = File.ReadAllText(_statePath);
            var map = JsonSerializer.Deserialize<Dictionary<string, UploadEntry>>(raw);
            if (map is not null)
            {
                foreach (var (k, v) in map) _state[k] = v;
            }
        }
        catch { }
    }

    void SaveState()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_statePath)!);
            var tmp = _statePath + ".tmp";
            File.WriteAllText(tmp, JsonSerializer.Serialize(_state));
            File.Move(tmp, _statePath, overwrite: true);
        }
        catch { }
    }

    public void Dispose()
    {
        _ch.Writer.TryComplete();
        _gate.Dispose();
    }
}
