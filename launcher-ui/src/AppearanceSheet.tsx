// Appearance sheet: original-color wallpapers (built-in presets and a local image), the three character
// avatars, and a layout reset button. Opened by long-pressing the wallpaper, the top-right control, or the
// Dock avatar.

import type { PointerEvent as ReactPointerEvent } from "react";
import { useRef, useState } from "react";
import { AVATAR_SRC } from "./generated.ts";
import {
	AVATARS,
	AVATAR_NAMES,
	WALLPAPER_NAMES,
	WALLPAPER_PRESETS,
} from "./layout.ts";
import type { AvatarId, LauncherState, Wallpaper } from "./types.ts";
import { CloseGlyph, UploadGlyph } from "./icons.tsx";

export type AppearanceSheetProps = {
	readonly state: LauncherState;
	readonly busy: boolean;
	readonly error: string | null;
	readonly saveFailed?: boolean;
	readonly onClose: () => void;
	readonly onAvatar: (avatar: AvatarId) => void;
	readonly onWallpaper: (wallpaper: Wallpaper) => void;
	readonly onPickFile: (file: File) => void;
	readonly onResetLayout: () => void;
};

export function AppearanceSheet(props: AppearanceSheetProps) {
	const { state, busy, error, saveFailed = false, onClose, onAvatar, onWallpaper, onPickFile, onResetLayout } = props;
	const fileRef = useRef<HTMLInputElement>(null);
	const [dragY, setDragY] = useState(0);
	const dragRef = useRef<{ pointerId: number; startY: number } | null>(null);

	const custom = state.wallpaper.kind === "custom" ? state.wallpaper : null;

	function headerDown(e: ReactPointerEvent<HTMLDivElement>) {
		if ((e.target as Element | null)?.closest(".rl-sheet-close")) return;
		if (e.pointerType === "mouse" && e.button !== 0) return;
		dragRef.current = { pointerId: e.pointerId, startY: e.clientY };
		try {
			e.currentTarget.setPointerCapture(e.pointerId);
		} catch {
			// ignore
		}
	}
	function headerMove(e: ReactPointerEvent<HTMLDivElement>) {
		const d = dragRef.current;
		if (!d || d.pointerId !== e.pointerId) return;
		setDragY(Math.max(0, e.clientY - d.startY));
	}
	function headerUp(e: ReactPointerEvent<HTMLDivElement>) {
		const d = dragRef.current;
		if (!d || d.pointerId !== e.pointerId) return;
		dragRef.current = null;
		if (dragY > 64) onClose();
		else setDragY(0);
	}

	return (
		<div className="rl-sheet-layer" onClick={onClose} data-rl-sheet="appearance" data-roam-appearance="">
			<section
				className="rl-sheet"
				role="dialog"
				aria-modal="true"
				aria-label="桌面设置"
				onClick={(e) => e.stopPropagation()}
				style={dragY > 0 ? { transform: `translateY(${dragY}px)`, transition: "none" } : undefined}
			>
				<div
					className="rl-sheet-head-wrap"
					onPointerDown={headerDown}
					onPointerMove={headerMove}
					onPointerUp={headerUp}
					onPointerCancel={headerUp}
				>
					<div className="rl-sheet-grip" aria-hidden="true" />
					<div className="rl-sheet-head">
						<h2>桌面设置</h2>
						<button type="button" className="rl-sheet-close" aria-label="关闭" onClick={onClose}>
							<CloseGlyph />
						</button>
					</div>
				</div>
				<div className="rl-sheet-body">
					<div className="rl-section">
						<div className="rl-section-title">
							<span>壁纸</span>
							<small>长按桌面空白处也能打开这里</small>
						</div>
						<div className="rl-wall-options" role="group" aria-label="壁纸">
							{WALLPAPER_PRESETS.map((id) => {
								const active = state.wallpaper.kind === "preset" && state.wallpaper.id === id;
								return (
									<button
										key={id}
										type="button"
										className={`rl-wp ${active ? "is-active" : ""}`}
										data-roam-wallpaper-option={id}
										aria-pressed={active}
										onClick={() => onWallpaper({ kind: "preset", id })}
									>
										<span className={`rl-wp-thumb rl-wp-${id}`} />
										<span className="rl-wp-label">{WALLPAPER_NAMES[id]}</span>
									</button>
								);
							})}
							<button type="button" className={`rl-wp ${custom ? "is-active" : ""}`} data-roam-wallpaper-option="custom" aria-pressed={custom !== null} onClick={() => fileRef.current?.click()}>
								{custom ? (
									<span className="rl-wp-thumb rl-wp-custom" style={{ backgroundImage: `url("${custom.dataUrl}")` }}>
										<span className="rl-wp-badge">本地</span>
									</span>
								) : (
									<span className="rl-wp-thumb rl-wp-upload">
										<UploadGlyph />
									</span>
								)}
								<span className="rl-wp-label">{busy ? "处理中…" : "本地图片"}</span>
							</button>
						</div>
						<input
							ref={fileRef}
							className="rl-file-input"
							type="file"
							accept="image/*"
							data-roam-wallpaper-input
							onChange={(e) => {
								const file = e.target.files?.[0];
								e.target.value = "";
								if (file) onPickFile(file);
							}}
						/>
						<p className={`rl-wall-hint ${error ? "is-error" : ""}`} role={error ? "alert" : undefined}>
							{error ?? (custom ? `已选本地图片${custom.name ? `「${custom.name}」` : ""}，只保存在这台设备上。` : "选一张本地图片当壁纸，只保存在这台设备上，不会上传。")}
						</p>
					</div>

					<div className="rl-section">
						<div className="rl-section-title">
							<span>形象</span>
							<small>点选即换，Dock 同步</small>
						</div>
						<div className="rl-avatar-options" role="group" aria-label="形象">
							{AVATARS.map((avatar) => {
								const active = state.avatar === avatar;
								return (
									<button
										key={avatar}
										type="button"
										data-avatar={avatar}
										data-roam-avatar-option={avatar}
										className={`rl-avatar-btn ${active ? "is-active" : ""}`}
										aria-pressed={active}
										aria-label={AVATAR_NAMES[avatar]}
										onClick={() => onAvatar(avatar)}
									>
										<span className="rl-avatar-art">
											<img alt="" src={AVATAR_SRC[avatar]} draggable={false} />
										</span>
										<b>{AVATAR_NAMES[avatar]}</b>
									</button>
								);
							})}
						</div>
					</div>
				</div>
				<div className="rl-sheet-foot">
					<button type="button" className="rl-reset" data-roam-reset-layout="" onClick={onResetLayout}>
						重置应用排列
					</button>
					<span className={`rl-sheet-meta ${saveFailed ? "is-error" : ""}`}>
						{saveFailed ? "保存失败，请重试" : "设置自动保存"}
						<br />
						{saveFailed ? "更改可能不会保留" : "保存在本机"}
					</span>
				</div>
			</section>
		</div>
	);
}
