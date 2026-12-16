using System.Globalization;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace LifeLog.Core;

public sealed record AgySessionSummaryRow(
    string ConversationId,
    string Title,
    string Preview,
    int StepCount,
    string LastModifiedTime,
    string WorkspaceUrisJson,
    string Source,
    string AgentName,
    string ParentConversationId,
    int NestingDepth,
    string LastUserInputTime);

public sealed class AgyTranscriptAccumulator
{
    public long NextOffset { get; set; }
    public DateTimeOffset? FirstUtc { get; set; }
    public DateTimeOffset? LastUtc { get; set; }
    public int Turns { get; set; }
    public string Model { get; set; } = "";
    public string LastReplyLine { get; set; } = "";
    public long InputTokens { get; set; }
    public long OutputTokens { get; set; }
    public long CacheReadTokens { get; set; }
    public HashSet<string> EditedFiles { get; } = new(StringComparer.OrdinalIgnoreCase);
    public HashSet<string> BriefTasks { get; } = new(StringComparer.OrdinalIgnoreCase);
    public HashSet<string> CandidateTasks { get; } = new(StringComparer.OrdinalIgnoreCase);
    public HashSet<string> CommandTasks { get; } = new(StringComparer.OrdinalIgnoreCase);
    public HashSet<string> UnlinkTasks { get; } = new(StringComparer.OrdinalIgnoreCase);
    public bool FirstUserPromptSeen { get; set; }
    public string? LastFingerprint { get; set; }
}

/// <summary>
/// Antigravity (~/.gemini/antigravity) 세션 DB·어노테이션(.pbtxt)·transcript.jsonl 순수 파서.
/// </summary>
public static partial class AgySessionParser
{
    const int BriefMax = 3;

    public static (string Cwd, string Project) DecodeWorkspaceUri(string? workspaceUrisJson)
    {
        if (string.IsNullOrWhiteSpace(workspaceUrisJson))
            return ("", "");

        try
        {
            using var doc = JsonDocument.Parse(workspaceUrisJson);
            if (doc.RootElement.ValueKind != JsonValueKind.Array)
                return ("", "");

            foreach (var item in doc.RootElement.EnumerateArray())
            {
                if (item.ValueKind != JsonValueKind.String) continue;
                var raw = (item.GetString() ?? "").Trim();
                if (raw.Length == 0) continue;

                var path = raw;
                if (path.StartsWith("file:///", StringComparison.OrdinalIgnoreCase))
                    path = path["file:///".Length..];
                else if (path.StartsWith("file://", StringComparison.OrdinalIgnoreCase))
                    path = path["file://".Length..];

                path = Uri.UnescapeDataString(path);
                if (path.Length >= 2 && char.IsLetter(path[0]) && path[1] == ':')
                    path = char.ToUpperInvariant(path[0]) + path[1..].Replace('/', '\\');

                var trimmed = path.TrimEnd('\\', '/');
                var idx = trimmed.LastIndexOfAny(['\\', '/']);
                var proj = idx >= 0 ? trimmed[(idx + 1)..] : trimmed;
                return (trimmed, proj);
            }
        }
        catch (JsonException) { }

        return ("", "");
    }

    public static string ParseAnnotationTitle(string? pbtxt)
    {
        if (string.IsNullOrWhiteSpace(pbtxt)) return "";
        var m = AnnotationTitlePattern().Match(pbtxt);
        if (!m.Success) return "";
        var raw = m.Groups[1].Value;
        return raw.Replace("\\\"", "\"").Replace("\\\\", "\\").Trim();
    }

    public static bool TryParseTimestamp(string? raw, out DateTimeOffset dto)
    {
        dto = default;
        if (string.IsNullOrWhiteSpace(raw)) return false;
        if (DateTimeOffset.TryParse(raw.Trim(), CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal | DateTimeStyles.AdjustToUniversal, out dto))
            return dto.Year >= 2000;
        return false;
    }

    public static void ParseTranscriptLines(IEnumerable<string> lines, AgyTranscriptAccumulator acc)
    {
        foreach (var raw in lines)
        {
            if (string.IsNullOrWhiteSpace(raw)) continue;
            JsonDocument? doc = null;
            try
            {
                doc = JsonDocument.Parse(raw);
                var root = doc.RootElement;
                if (root.ValueKind != JsonValueKind.Object) continue;

                if (root.TryGetProperty("created_at", out var tsEl)
                    && tsEl.ValueKind == JsonValueKind.String
                    && TryParseTimestamp(tsEl.GetString(), out var ts))
                {
                    if (acc.FirstUtc is null || ts < acc.FirstUtc.Value) acc.FirstUtc = ts;
                    if (acc.LastUtc is null || ts > acc.LastUtc.Value) acc.LastUtc = ts;
                }

                var type = root.TryGetProperty("type", out var tEl) && tEl.ValueKind == JsonValueKind.String
                    ? tEl.GetString() : null;

                if (string.Equals(type, "USER_INPUT", StringComparison.Ordinal))
                {
                    var src = root.TryGetProperty("source", out var sEl) && sEl.ValueKind == JsonValueKind.String
                        ? sEl.GetString() : null;
                    if (!string.Equals(src, "USER_EXPLICIT", StringComparison.Ordinal))
                        continue;

                    acc.Turns++;
                    var content = root.TryGetProperty("content", out var cEl) && cEl.ValueKind == JsonValueKind.String
                        ? cEl.GetString() ?? "" : "";
                    var cleanUser = StripUserMetadata(content);
                    ExtractTaskSignals(cleanUser, acc);
                    acc.FirstUserPromptSeen = true;
                }
                else if (string.Equals(type, "PLANNER_RESPONSE", StringComparison.Ordinal))
                {
                    if (root.TryGetProperty("model", out var mEl) && mEl.ValueKind == JsonValueKind.String)
                    {
                        var model = (mEl.GetString() ?? "").Trim();
                        if (model.Length > 0 && !model.StartsWith('<'))
                            acc.Model = model;
                    }

                    if (root.TryGetProperty("input_tokens", out var inEl) && inEl.TryGetInt64(out var inp))
                        acc.InputTokens += Math.Max(0, inp);
                    if (root.TryGetProperty("output_tokens", out var outEl) && outEl.TryGetInt64(out var outp))
                        acc.OutputTokens += Math.Max(0, outp);
                    if (root.TryGetProperty("cache_read_tokens", out var crEl) && crEl.TryGetInt64(out var crp))
                        acc.CacheReadTokens += Math.Max(0, crp);

                    if (root.TryGetProperty("content", out var rcEl) && rcEl.ValueKind == JsonValueKind.String)
                    {
                        var fl = ExtractFirstLine(rcEl.GetString() ?? "");
                        if (fl.Length > 0) acc.LastReplyLine = fl;
                    }

                    if (root.TryGetProperty("tool_calls", out var tcEl) && tcEl.ValueKind == JsonValueKind.Array)
                    {
                        foreach (var tc in tcEl.EnumerateArray())
                        {
                            if (tc.ValueKind != JsonValueKind.Object) continue;
                            var toolName = tc.TryGetProperty("name", out var nEl) && nEl.ValueKind == JsonValueKind.String
                                ? nEl.GetString() : null;
                            if (toolName is not ("write_file" or "edit_file")) continue;
                            if (tc.TryGetProperty("args", out var aEl) && aEl.ValueKind == JsonValueKind.Object
                                && aEl.TryGetProperty("Path", out var pEl) && pEl.ValueKind == JsonValueKind.String)
                            {
                                var fp = (pEl.GetString() ?? "").Trim().Trim('"');
                                if (fp.Length > 0)
                                    acc.EditedFiles.Add(fp.ToLowerInvariant());
                            }
                        }
                    }
                }
            }
            catch (JsonException) { }
            finally
            {
                doc?.Dispose();
            }
        }
    }

    public static string BuildSummary(string? title, string? lastReplyLine, string? preview)
    {
        var t = CollapseSpaces(title);
        var r = CollapseSpaces(lastReplyLine);
        var p = CollapseSpaces(preview);

        string res;
        if (t.Length > 0 && r.Length > 0)
            res = $"[{t}] {r}";
        else if (t.Length > 0)
            res = t;
        else if (r.Length > 0)
            res = r;
        else
            res = p;

        return res.Length > 300 ? res[..300] : res;
    }

    public static void ExtractTaskSignalsFromText(string text, HashSet<string> target)
    {
        if (string.IsNullOrWhiteSpace(text)) return;
        foreach (Match m in TaskPattern().Matches(text))
            target.Add("T" + m.Groups[1].Value);
    }

    static void ExtractTaskSignals(string text, AgyTranscriptAccumulator acc)
    {
        if (string.IsNullOrWhiteSpace(text)) return;

        foreach (Match m in SlashTaskPattern().Matches(text))
        {
            var body = m.Groups[1].Value;
            foreach (Match tm in SignedTaskPattern().Matches(body))
            {
                var tid = "T" + tm.Groups[2].Value;
                if (!string.IsNullOrEmpty(tm.Groups[1].Value))
                {
                    acc.CommandTasks.Remove(tid);
                    acc.UnlinkTasks.Add(tid);
                }
                else
                {
                    acc.UnlinkTasks.Remove(tid);
                    acc.CommandTasks.Add(tid);
                }
            }
        }

        foreach (Match m in ThisSessionPattern().Matches(text))
        {
            foreach (Match tm in TaskPattern().Matches(m.Groups[1].Value))
            {
                var tid = "T" + tm.Groups[1].Value;
                acc.UnlinkTasks.Remove(tid);
                acc.CommandTasks.Add(tid);
            }
        }

        var mentioned = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        ExtractTaskSignalsFromText(text, mentioned);
        if (mentioned.Count == 0) return;

        if (!acc.FirstUserPromptSeen && mentioned.Count <= BriefMax)
        {
            foreach (var tid in mentioned) acc.BriefTasks.Add(tid);
        }
        else
        {
            foreach (var tid in mentioned) acc.CandidateTasks.Add(tid);
        }
    }

    static string StripUserMetadata(string raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return "";
        var s = MetadataBlockPattern().Replace(raw, " ");
        s = SettingsChangePattern().Replace(s, " ");
        s = UserRequestTagPattern().Replace(s, " ");
        return s.Trim();
    }

    static string ExtractFirstLine(string text)
    {
        foreach (var raw in text.Split('\n'))
        {
            var s = LeadingMarkdownPattern().Replace(raw, "").Trim();
            s = s.Replace("**", "").Replace("`", "").Trim();
            if (s.Length > 0)
                return s.Length > 120 ? s[..120] : s;
        }
        return "";
    }

    static string CollapseSpaces(string? s) =>
        string.IsNullOrWhiteSpace(s) ? "" : SpaceRunsPattern().Replace(s, " ").Trim();

    [GeneratedRegex("""title:\s*"((?:[^"\\]|\\.)*)" """, RegexOptions.IgnorePatternWhitespace)]
    private static partial Regex AnnotationTitlePattern();

    [GeneratedRegex(@"(?<![0-9A-Za-z])T(\d{1,6})(?!\d)")]
    private static partial Regex TaskPattern();

    [GeneratedRegex(@"^\s*/할일\b(.*)$", RegexOptions.Multiline)]
    private static partial Regex SlashTaskPattern();

    [GeneratedRegex(@"([-−]|풀기\s*)?T?(\d{1,6})\b")]
    private static partial Regex SignedTaskPattern();

    [GeneratedRegex(@"이 세션은\s*((?:T\d{1,6}[\s,와과및]*)+)")]
    private static partial Regex ThisSessionPattern();

    [GeneratedRegex(@"<ADDITIONAL_METADATA>.*?</ADDITIONAL_METADATA>", RegexOptions.Singleline)]
    private static partial Regex MetadataBlockPattern();

    [GeneratedRegex(@"<USER_SETTINGS_CHANGE>.*?</USER_SETTINGS_CHANGE>", RegexOptions.Singleline)]
    private static partial Regex SettingsChangePattern();

    [GeneratedRegex(@"</?USER_REQUEST>")]
    private static partial Regex UserRequestTagPattern();

    [GeneratedRegex(@"^[#>*\-\s]+")]
    private static partial Regex LeadingMarkdownPattern();

    [GeneratedRegex(@"\s+")]
    private static partial Regex SpaceRunsPattern();
}
