using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using LifeLog.Collector.Windows.Sources;
using LifeLog.Collector.Windows.Sources.Recording;
using LifeLog.Core;
using NAudio.CoreAudioApi;

namespace LifeLog.Collector.Windows;

/// <summary>
/// 디스코드 녹음 설정 명령. 값은 플러그인 설치 설정(DB)과 비밀값 저장소에 쓰고 실행 중인 수집기에 다시 읽기를 요청한다.
/// 같은 값을 데스크톱 설정 › 플러그인 화면에서도 바꿀 수 있다. 토큰·사용자 ID는 화면·로그에 내지 않는다.
/// </summary>
static class DiscordCli
{
    /// <summary>렌더(출력) 장치 목록. --json이면 [{ id, name, default }](데스크톱 설정 화면이 장치 고르기에 쓴다).</summary>
    public static async Task<int> Devices(bool json)
    {
        var list = new List<(string Id, string Name, bool Default)>();
        using (var en = new MMDeviceEnumerator())
        {
            string? defId = null;
            try { using var d = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia); defId = d.ID; } catch { }
            foreach (var d in en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
                using (d) list.Add((d.ID, d.FriendlyName, d.ID == defId));
        }
        if (json)
        {
            Console.OutputEncoding = Encoding.UTF8;
            Console.WriteLine(JsonSerializer.Serialize(list.Select(x => new { id = x.Id, name = x.Name, @default = x.Default })));
            return 0;
        }
        var cur = await CurrentSettingAsync(DiscordSettings.OutputPlugin, "output_device");
        Console.WriteLine("렌더(출력) 장치:");
        foreach (var (id, name, def) in list)
            Console.WriteLine($"{(id == cur ? "* " : "  ")}{name}{(def ? "  (기본)" : "")}\n    {id}");
        Console.WriteLine(string.IsNullOrEmpty(cur) ? "고른 장치 없음. discord-device <이름 일부|ID>" : $"고른 장치: {cur}");
        return 0;
    }

    public static async Task<int> SetDevice(string key)
    {
        key = key.Trim();
        if (key.Length == 0) throw new ArgumentException("장치 이름 일부나 ID가 필요합니다(discord-devices로 확인)");
        string id, name;
        using (var en = new MMDeviceEnumerator())
        using (var d = DiscordOutputSource.FindDevice(en, key)) { id = d.ID; name = d.FriendlyName; }
        // 이름은 언어·드라이버 갱신으로 바뀔 수 있어 ID를 저장한다. 이름은 드라이버를 다시 깔아 ID가 바뀔 때 찾는 데 쓴다
        await SetSettingAsync(DiscordSettings.OutputPlugin, "output_device_name", JsonValue.Create(name), reload: false);
        await SetSettingAsync(DiscordSettings.OutputPlugin, "output_device", JsonValue.Create(id));
        Console.WriteLine($"상시 녹음 장치: {name}\n    {id}");
        return 0;
    }

    /// <summary>입력(마이크) 장치 목록. --json이면 [{ id, name, default }](default = 기본 통신 입력 장치).</summary>
    public static async Task<int> MicDevices(bool json)
    {
        var list = new List<(string Id, string Name, bool Default, string? InstanceId)>();
        using (var en = new MMDeviceEnumerator())
        {
            string? defId = null;
            try { using var d = en.GetDefaultAudioEndpoint(DataFlow.Capture, Role.Communications); defId = d.ID; } catch { }
            foreach (var d in en.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active))
                using (d)
                {
                    var name = d.FriendlyName;
                    if (!json)
                        try { var v = d.AudioEndpointVolume; name += $"  [볼륨 {v.MasterVolumeLevelScalar * 100:F0}%{(v.Mute ? ", 음소거" : "")}]"; } catch { }
                    list.Add((d.ID, name, d.ID == defId, InputDeviceInfo.Of(d).InstanceId));
                }
        }
        if (json)
        {
            Console.OutputEncoding = Encoding.UTF8;
            Console.WriteLine(JsonSerializer.Serialize(list.Select(x => new { id = x.Id, name = x.Name, @default = x.Default, instance_id = x.InstanceId })));
            return 0;
        }
        var cur = await CurrentSettingAsync(LaptopMicSettings.Plugin, "input_device");
        Console.WriteLine("입력(마이크) 장치:");
        foreach (var (id, name, def, instanceId) in list)
            Console.WriteLine($"{(id == cur ? "* " : "  ")}{name}{(def ? "  (기본 통신)" : "")}\n    {id}{(instanceId is null ? "" : $"\n    {instanceId}")}");
        Console.WriteLine(string.IsNullOrEmpty(cur) ? "고른 장치 없음: 기본 통신 입력 장치를 씁니다. 바꾸기: mic-device <이름 일부|ID>" : $"고른 장치: {cur}");
        return 0;
    }

    public static async Task<int> SetMicDevice(string key)
    {
        key = key.Trim();
        if (key.Length == 0) throw new ArgumentException("장치 이름 일부나 ID, 또는 default가 필요합니다(mic-devices로 확인)");
        if (key == "default")
        {
            await SetSettingAsync(LaptopMicSettings.Plugin, "input_device", JsonValue.Create(""));
            Console.WriteLine("마이크 녹음 장치: Windows 기본 통신 입력 장치");
            return 0;
        }
        string id, name;
        using (var en = new MMDeviceEnumerator())
        using (var d = LaptopMicSource.FindDevice(en, key)) { id = d.ID; name = d.FriendlyName; }
        await SetSettingAsync(LaptopMicSettings.Plugin, "input_device", JsonValue.Create(id));
        Console.WriteLine($"마이크 녹음 장치: {name}\n    {id}");
        return 0;
    }

    /// <summary>시험용: 노트북 마이크 소스만 N초 돌려 생긴 파일 기록을 찍는다. 행은 내지 않는다(DB·실행 중인 수집기와 무관).
    /// 장치는 --device(없으면 기본 통신 입력). 녹음 위치는 SECONDBRAIN_RECORDINGS(없으면 평소 위치).</summary>
    public static int MicTest(string[] args)
    {
        var secs = args.Length > 0 && int.TryParse(args[0], out var n) ? n : 60;
        var i = Array.IndexOf(args, "--device");
        LaptopMicSettings.Apply(JsonDocument.Parse(JsonSerializer.Serialize(new { input_device = i >= 0 && i + 1 < args.Length ? args[i + 1] : "" })).RootElement);
        Console.WriteLine($"녹음 위치: {Path.Combine(RecordingPaths.Root, LaptopMicSource.Folder)}, {secs}초");
        double max = -120, sum = 0; int cnt = 0; long last = Environment.TickCount64;
        if (args.Contains("--levels"))
            WasapiSegmentCapture.Level = (_, db) =>
            {
                max = Math.Max(max, db); sum += db; cnt++;
                if (Environment.TickCount64 - last < 5000) return;
                Console.WriteLine($"{DateTime.Now:HH:mm:ss} 레벨 5초: 평균 {sum / cnt:F1} dBFS, 최대 {max:F1} dBFS");
                max = -120; sum = 0; cnt = 0; last = Environment.TickCount64;
            };
        var src = new LaptopMicSource(m => Console.WriteLine($"{DateTime.Now:HH:mm:ss} {m}"));
        src.Start(ev => Console.WriteLine(JsonSerializer.Serialize(ev)));
        Thread.Sleep(TimeSpan.FromSeconds(secs));
        src.Dispose();
        return 0;
    }

    /// <summary>디스코드 통화 감지 확인: N초 동안 2초마다 Discord 오디오 세션과 판정(통화 중/아님)을 찍는다.</summary>
    public static int CallStatus(string[] args)
    {
        var secs = args.Length > 0 && int.TryParse(args[0], out var n) ? n : 10;
        using var en = new MMDeviceEnumerator();
        var end = Environment.TickCount64 + secs * 1000L;
        do
        {
            var lines = new List<string>();
            var (cap, ren) = DiscordCall.Probe(en, lines.Add);
            Console.WriteLine($"{DateTime.Now:HH:mm:ss} 입력 {(cap ? "활성" : "-")}, 출력 {(ren ? "활성" : "-")} → {DiscordCall.Why}");
            foreach (var l in lines) Console.WriteLine("    " + l);
            Thread.Sleep(2000);
        } while (Environment.TickCount64 < end);
        return 0;
    }

    public static async Task<int> Token()
    {
        if (Console.IsInputRedirected) throw new InvalidOperationException("터미널에서 직접 실행하세요(표준 입력 리디렉션은 받지 않습니다). 데스크톱 설정 › 플러그인에서도 넣을 수 있습니다");
        Console.WriteLine("디스코드 봇 토큰과 따라갈 사용자 ID를 넣습니다. 입력한 글자는 화면에 보이지 않습니다. 토큰은 DPAPI(이 Windows 사용자)로 암호화해 이 PC에만 저장합니다.");
        var token = ReadHidden("봇 토큰: ").Trim();
        if (token.Length < 20) throw new ArgumentException("토큰이 너무 짧습니다");
        var idText = ReadHidden("따라갈 사용자 ID(숫자): ").Trim();
        if (!ulong.TryParse(idText, out _) || idText.Length < 15) throw new ArgumentException("사용자 ID는 17~20자리 숫자입니다");
        SecretStore.Set(DiscordSettings.BotPlugin, DiscordSettings.TokenKey, token);
        await SetSettingAsync(DiscordSettings.BotPlugin, "target_user_id", JsonValue.Create(idText));
        Console.WriteLine("저장했습니다. 켜기: discord-bot on|auto, 트레이 메뉴 '디스코드 봇 녹음' 또는 데스크톱 녹음 화면");
        return 0;
    }

    /// <summary>discord-bot [off|on|auto]. 인자가 없으면 지금 모드·자동 목록·수집기 상태를 보여 준다.</summary>
    public static async Task<int> Bot(string arg)
    {
        if (arg is not ("on" or "off" or "auto"))
        {
            var on = await CurrentSettingAsync(DiscordSettings.BotPlugin, "enabled");
            var auto = await CurrentSettingAsync(DiscordSettings.BotPlugin, "auto_only");
            var targets = await CurrentSettingAsync(DiscordSettings.BotPlugin, "auto_targets");
            Console.WriteLine($"봇 녹음 {(on != "true" ? "꺼짐" : auto == "true" ? "자동" : "켜짐")}, 토큰 {(SecretStore.Has(DiscordSettings.BotPlugin, DiscordSettings.TokenKey) ? "있음" : "없음")}");
            if (targets is { Length: > 2 }) Console.WriteLine($"자동 목록: {targets}");
            // 실행 중인 수집기가 2초마다 쓰는 상태(데스크톱 녹음 화면과 같은 것)
            try
            {
                var f = new FileInfo(DiscordBotSource.StatusPath);
                if (f.Exists && DateTime.Now - f.LastWriteTime < TimeSpan.FromSeconds(10))
                {
                    var st = JsonDocument.Parse(File.ReadAllText(f.FullName)).RootElement;
                    Console.WriteLine($"수집기 상태: {st.GetProperty("state").GetString()} · {st.GetProperty("message").GetString()}");
                }
                else Console.WriteLine("수집기 상태: 없음(수집기가 꺼져 있거나 봇 플러그인이 꺼짐)");
            }
            catch (Exception e) when (e is IOException or JsonException or KeyNotFoundException) { }
            return 0;
        }
        if (arg != "off") await SetSettingAsync(DiscordSettings.BotPlugin, "auto_only", JsonValue.Create(arg == "auto"), reload: false);
        await SetSettingAsync(DiscordSettings.BotPlugin, "enabled", JsonValue.Create(arg != "off"));
        Console.WriteLine(arg == "on" ? "봇 녹음 켜짐(어디든 따라감)" : arg == "auto" ? "봇 녹음 자동(등록한 서버·채널에서만)" : "봇 녹음 꺼짐");
        return 0;
    }

    /// <summary>이 기기의 설치 설정 한 칸을 DB에 쓰고 실행 중인 수집기에 다시 읽기를 요청한다.</summary>
    internal static async Task SetSettingAsync(string plugin, string key, JsonNode value, bool reload = true)
    {
        var cfg = Config.Load() ?? throw new InvalidOperationException(Config.MissingHint());
        await using var db = Db.Open(cfg);
        var inst = await db.GetInstallAsync(plugin, cfg.Device) ?? throw new InvalidOperationException($"{plugin}가 이 기기에 설치되지 않았습니다");
        var o = JsonNode.Parse(inst.Settings.ValueKind == JsonValueKind.Object ? inst.Settings.GetRawText() : "{}")!.AsObject();
        o[key] = value;
        await db.SetInstallAsync(plugin, cfg.Device, inst.InstalledVersion, inst.Enabled, o.ToJsonString(), JsonSerializer.Serialize(inst.Granted));
        if (reload && Cli.Reload()) Console.WriteLine("실행 중인 수집기에 다시 읽기를 요청했습니다");
    }

    internal static async Task<string?> CurrentSettingAsync(string plugin, string key)
    {
        var cfg = Config.Load();
        if (cfg is null) return null;
        await using var db = Db.Open(cfg);
        var inst = await db.GetInstallAsync(plugin, cfg.Device);
        if (inst is null || inst.Settings.ValueKind != JsonValueKind.Object || !inst.Settings.TryGetProperty(key, out var v)) return null;
        return v.ValueKind == JsonValueKind.String ? v.GetString() : v.GetRawText();
    }

    /// <summary>
    /// 헤드리스 디스코드 봇 녹음 워커(어느 기기에서나 sb-node worker가 실행 가능).
    /// 환경 변수 DISCORD_BOT_TOKEN, DISCORD_TARGET_USER_ID, DISCORD_AUTO_TARGETS(쉼표 구분), SB_API_URL, SB_API_KEY 사용.
    /// 녹음 파일이 끝날 때마다 /api/blobs(kind=recording, device=discord-bot)로 자동 업로드해 서버 전사 큐에 올린다.
    /// </summary>
    public static async Task<int> BotWorker(string[] args)
    {
        var mode = "auto";
        var mi = Array.IndexOf(args, "--mode");
        if (mi >= 0 && mi + 1 < args.Length) mode = args[mi + 1].Trim().ToLowerInvariant();
        if (mode is not ("on" or "auto")) mode = "auto";

        var targetUser = (Environment.GetEnvironmentVariable("DISCORD_TARGET_USER_ID") ?? "").Trim();
        var targetsRaw = Environment.GetEnvironmentVariable("DISCORD_AUTO_TARGETS") ?? "";
        var targets = targetsRaw.Split([',', '\n', '\r', ';'], StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);

        var botJson = JsonSerializer.Serialize(new
        {
            enabled = true,
            auto_only = mode == "auto",
            target_user_id = targetUser,
            auto_targets = targets,
        });
        DiscordSettings.Apply(null, JsonDocument.Parse(botJson).RootElement);

        var apiUrl = (Environment.GetEnvironmentVariable("SB_API_URL") ?? "").Trim().TrimEnd('/');
        var apiKey = (Environment.GetEnvironmentVariable("SB_API_KEY") ?? "").Trim();
        using var http = apiUrl.Length > 0 && apiKey.Length > 0
            ? new System.Net.Http.HttpClient { BaseAddress = new Uri(apiUrl), Timeout = TimeSpan.FromMinutes(10) }
            : null;
        if (http is not null)
            http.DefaultRequestHeaders.Authorization = new System.Net.Http.Headers.AuthenticationHeaderValue("Bearer", apiKey);

        using var stop = new CancellationTokenSource();
        Console.CancelKeyPress += (_, e) => { e.Cancel = true; stop.Cancel(); };
        AppDomain.CurrentDomain.ProcessExit += (_, _) => stop.Cancel();

        Console.WriteLine($"[discord-bot-worker] 시작 (mode={mode}, target={(targetUser.Length > 0 ? "set" : "missing")}, autoTargets={targets.Length}, upload={(http is not null ? apiUrl : "off")}, root={RecordingPaths.Root})");

        using var src = new DiscordBotSource(msg => Console.WriteLine(msg));
        src.Start(ev =>
        {
            var rel = ev.GetValueOrDefault("file")?.ToString();
            var sha = ev.GetValueOrDefault("sha256")?.ToString();
            if (http is null || string.IsNullOrWhiteSpace(rel)) return;
            _ = Task.Run(async () =>
            {
                try
                {
                    var abs = Path.Combine(RecordingPaths.Root, DiscordBotSource.Folder, rel.Replace('/', Path.DirectorySeparatorChar));
                    if (!File.Exists(abs)) return;
                    var fileParam = $"{DiscordBotSource.Folder}/{rel.Replace('\\', '/')}";
                    var q = $"/api/blobs?kind=recording&device=discord-bot&file={Uri.EscapeDataString(fileParam)}&name={Uri.EscapeDataString(Path.GetFileName(abs))}"
                        + (string.IsNullOrWhiteSpace(sha) ? "" : $"&sha256={Uri.EscapeDataString(sha)}");
                    await using var fs = File.OpenRead(abs);
                    using var content = new System.Net.Http.StreamContent(fs);
                    content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("audio/mp4");
                    using var resp = await http.PutAsync(q, content);
                    if (resp.IsSuccessStatusCode)
                        Console.WriteLine($"[discord-bot-worker] 업로드 완료: {fileParam}");
                    else
                        Console.Error.WriteLine($"[discord-bot-worker] 업로드 실패({(int)resp.StatusCode}): {fileParam}");
                }
                catch (Exception ex)
                {
                    Console.Error.WriteLine($"[discord-bot-worker] 업로드 예외({rel}): {ex.Message}");
                }
            });
        });

        // 봇이 볼 수 있는 서버·음성 채널 목록을 서버에 주기 동기화(기기별 설정 UI 선택기용)
        var nodeId = (Environment.GetEnvironmentVariable("SB_NODE_ID") ?? "").Trim();
        _ = Task.Run(async () =>
        {
            if (http is null || nodeId.Length == 0) return;
            string? lastSent = null;
            while (!stop.IsCancellationRequested)
            {
                try
                {
                    if (File.Exists(DiscordBotSource.CatalogPath))
                    {
                        var raw = await File.ReadAllTextAsync(DiscordBotSource.CatalogPath, stop.Token);
                        if (!string.IsNullOrWhiteSpace(raw) && raw != lastSent)
                        {
                            using var content = new System.Net.Http.StringContent(raw, Encoding.UTF8, "application/json");
                            using var resp = await http.PutAsync($"/api/nodes/{Uri.EscapeDataString(nodeId)}/discord-catalog", content, stop.Token);
                            if (resp.IsSuccessStatusCode) lastSent = raw;
                        }
                    }
                }
                catch (OperationCanceledException) { break; }
                catch { }
                try { await Task.Delay(TimeSpan.FromSeconds(15), stop.Token); } catch (OperationCanceledException) { break; }
            }
        });

        try { await Task.Delay(Timeout.Infinite, stop.Token); } catch (OperationCanceledException) { }
        Console.WriteLine("[discord-bot-worker] 종료");
        return 0;
    }

    /// <summary>시험용: WAV를 상시 녹음의 구간 규칙에 흘려 어떤 파일이 생기는지 본다. 행은 내지 않는다.</summary>
    public static int Simulate(string wav)
    {
        if (string.IsNullOrEmpty(Environment.GetEnvironmentVariable("SECONDBRAIN_RECORDINGS")))
            Environment.SetEnvironmentVariable("SECONDBRAIN_RECORDINGS", Path.Combine(Path.GetTempPath(), "secondbrain-simulate"));
        Console.WriteLine("녹음 위치: " + RecordingPaths.Root);
        DiscordOutputSource.Simulate(wav, ev => Console.WriteLine(JsonSerializer.Serialize(ev)), Console.WriteLine);
        return 0;
    }

    private static string ReadHidden(string prompt)
    {
        Console.Write(prompt);
        var sb = new StringBuilder();
        while (true)
        {
            var k = Console.ReadKey(intercept: true);
            if (k.Key == ConsoleKey.Enter) break;
            if (k.Key == ConsoleKey.Backspace) { if (sb.Length > 0) sb.Length--; continue; }
            if (!char.IsControl(k.KeyChar)) sb.Append(k.KeyChar);
        }
        Console.WriteLine();
        return sb.ToString();
    }
}
