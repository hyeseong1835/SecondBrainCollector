using System.Linq;
using Xunit;

namespace LifeLog.Core.Tests;

public sealed class AgySessionParserTests
{
    [Fact]
    public void DecodeWorkspaceUri_handles_percent_encoded_windows_paths_and_empty()
    {
        var (cwd, proj) = AgySessionParser.DecodeWorkspaceUri("[\"file:///c%3A/Users/hyese/Documents/Dev/SecondBrain\"]");
        Assert.Equal("C:\\Users\\hyese\\Documents\\Dev\\SecondBrain", cwd);
        Assert.Equal("SecondBrain", proj);

        var (cwd2, proj2) = AgySessionParser.DecodeWorkspaceUri("");
        Assert.Equal("", cwd2);
        Assert.Equal("", proj2);
    }

    [Fact]
    public void ParseAnnotationTitle_extracts_unescaped_title()
    {
        var title = AgySessionParser.ParseAnnotationTitle("""title:"T132 \"진행\" 상황 확인" last_user_view_time:{seconds:1797426258}""");
        Assert.Equal("T132 \"진행\" 상황 확인", title);
    }

    [Fact]
    public void ParseTranscriptLines_extracts_turns_model_tokens_files_summary_and_tasks()
    {
        var lines = new[]
        {
            """{"step_index":0,"source":"USER_EXPLICIT","type":"USER_INPUT","created_at":"2026-12-16T12:32:05Z","content":"<USER_REQUEST>\nT132 진행\n</USER_REQUEST>\n<ADDITIONAL_METADATA>\nfoo\n</ADDITIONAL_METADATA>"}""",
            """{"step_index":1,"source":"MODEL","type":"PLANNER_RESPONSE","created_at":"2026-12-16T12:32:10Z","model":"gemini-4-neon-medium","input_tokens":1000,"cache_read_tokens":500,"output_tokens":200,"tool_calls":[{"name":"edit_file","args":{"Path":"C:\\repo\\a.cs"}}]}""",
            """{"step_index":2,"source":"USER_EXPLICIT","type":"USER_INPUT","created_at":"2026-12-16T12:35:00Z","content":"/할일 T140 -T132\nT150도 참고"}""",
            """{"step_index":3,"source":"MODEL","type":"PLANNER_RESPONSE","created_at":"2026-12-16T12:36:00Z","model":"gemini-4-neon-medium","input_tokens":1500,"cache_read_tokens":1000,"output_tokens":300,"content":"**완료**: 모든 파일을 수정했습니다.\n세부 내용"}"""
        };

        var acc = new AgyTranscriptAccumulator();
        AgySessionParser.ParseTranscriptLines(lines, acc);

        Assert.Equal(2, acc.Turns);
        Assert.Equal("gemini-4-neon-medium", acc.Model);
        Assert.Equal(2500, acc.InputTokens);
        Assert.Equal(500, acc.OutputTokens);
        Assert.Equal(1500, acc.CacheReadTokens);
        Assert.Single(acc.EditedFiles);
        Assert.Equal("완료: 모든 파일을 수정했습니다.", acc.LastReplyLine);
        Assert.Contains("T132", acc.BriefTasks);
        Assert.Contains("T140", acc.CommandTasks);
        Assert.Contains("T132", acc.UnlinkTasks);
        Assert.Contains("T150", acc.CandidateTasks);
        Assert.Equal("[T132 작업] 완료: 모든 파일을 수정했습니다.", AgySessionParser.BuildSummary("T132 작업", acc.LastReplyLine, ""));
    }
}
