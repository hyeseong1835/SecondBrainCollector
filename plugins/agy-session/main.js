// Antigravity (AGY) 세션 수집기.
// 네이티브 소스(agy_session)가 conversation_summaries.db 및 transcript.jsonl을 증분 스캔해 보내는 이벤트를
// session_id 키로 span 테이블에 기록한다.
export default {
  start(ctx) {
    ctx.on("agy_session", ev => {
      if (!ev || !ev.session_id || !ev.start) return;
      ctx.span.put("session", {
        start: ev.start,
        end: ev.end || ev.start,
        session_id: String(ev.session_id),
        title: ev.title ? String(ev.title) : "",
        cwd: ev.cwd ? String(ev.cwd) : "",
        project: ev.project ? String(ev.project) : "",
        turns: Number(ev.turns || 0),
        files_changed: Number(ev.files_changed || 0),
        model: ev.model ? String(ev.model) : "",
        summary: ev.summary ? String(ev.summary) : "",
        input_tokens: Number(ev.input_tokens || 0),
        output_tokens: Number(ev.output_tokens || 0),
        cache_read_tokens: Number(ev.cache_read_tokens || 0),
        subagent_count: Number(ev.subagent_count || 0),
        brief_tasks: ev.brief_tasks ? String(ev.brief_tasks) : "",
        candidate_tasks: ev.candidate_tasks ? String(ev.candidate_tasks) : "",
        task_ids: ev.task_ids ? String(ev.task_ids) : "",
        unlink_tasks: ev.unlink_tasks ? String(ev.unlink_tasks) : ""
      }, { key: String(ev.session_id) });
    });
  },
  stop(ctx) {}
};
