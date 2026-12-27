// The renderer of each request's runtime environment observation.
// It adds objective environment facts only: no identity, collaboration rules, workflows or instructions.
// The JSON values keep their own markup escaped, so no value can close the `<roam_environment>` tag or forge prompt text.

/** The tagged section key of the per-request environment observation. */
export const ROAM_ENVIRONMENT_KEY = "roam_environment";

/** Environment variable naming the runtime snapshot file (Android / PRoot launcher writes it). */
export const ROAM_RUNTIME_FILE_ENV = "ROAM_RUNTIME_FILE";

/** The neutral factual preface in front of every environment observation JSON document. */
export const ROAM_ENVIRONMENT_PREFACE =
	"本次请求时从运行环境读取的观测数据（手机本机 PRoot 环境与当前 Pi 会话）。`status` 为 `fresh` 表示快照有效；其他 `status` 仅含状态与 `reason`，不含快照字段。桌面状态见 `<roam_desktop_state>` 节。";

/**
 * Renders an observation object as the dynamic section's text: preface + JSON whose `<`, `>`, `&` and line
 * separators are escaped, so no value inside the data can close the `<roam_environment>` tag or forge prompt text.
 */
export function renderEnvironmentText(observation: unknown): string {
	const json = JSON.stringify(observation, null, 2)
		.replaceAll("&", "\\u0026")
		.replaceAll("<", "\\u003c")
		.replaceAll(">", "\\u003e")
		.replaceAll("\u2028", "\\u2028")
		.replaceAll("\u2029", "\\u2029");
	return `${ROAM_ENVIRONMENT_PREFACE}\n\n${json}`;
}
