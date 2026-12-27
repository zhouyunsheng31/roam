// Client-side local image processing for custom wallpapers. Runs entirely in the browser; the image is
// resized/compressed locally and stored as a data URL, never sent anywhere.

type Size = { readonly width: number; readonly height: number };

/** Resizes a local image so its long edge is ≤ 1280 px and encodes it to a JPEG data URL. */
export async function fileToWallpaper(file: File): Promise<{ dataUrl: string; name: string }> {
	if (!file.type.startsWith("image/")) throw new Error("请选择图片文件");
	const source = await decodeImage(file);
	try {
		const maxEdge = 1280;
		const scale = Math.min(1, maxEdge / Math.max(source.width, source.height));
		const width = Math.max(1, Math.round(source.width * scale));
		const height = Math.max(1, Math.round(source.height * scale));
		const canvas = document.createElement("canvas");
		canvas.width = width;
		canvas.height = height;
		const ctx = canvas.getContext("2d");
		if (ctx === null) throw new Error("浏览器无法处理这张图片");
		// Fill a dark base first so transparent PNGs do not turn white behind a launcher.
		ctx.fillStyle = "#0b1220";
		ctx.fillRect(0, 0, width, height);
		ctx.drawImage(source.image, 0, 0, width, height);
		let quality = 0.84;
		let dataUrl = canvas.toDataURL("image/jpeg", quality);
		while (dataUrl.length > 3_200_000 && quality > 0.48) {
			quality -= 0.1;
			dataUrl = canvas.toDataURL("image/jpeg", quality);
		}
		if (dataUrl.length > 3_900_000) throw new Error("图片太大，请换一张小一点的图片");
		return { dataUrl, name: file.name.slice(0, 80) };
	} finally {
		source.close?.();
	}
}

async function decodeImage(
	file: File,
): Promise<{ readonly image: CanvasImageSource; readonly width: number; readonly height: number; readonly close?: () => void }> {
	if (typeof createImageBitmap === "function") {
		try {
			const bitmap = await createImageBitmap(file);
			return { image: bitmap, width: bitmap.width, height: bitmap.height, close: () => bitmap.close() };
		} catch {
			// Fall through to the <img> path (some formats/WebViews).
		}
	}
	const url = URL.createObjectURL(file);
	try {
		const image = new Image();
		image.decoding = "async";
		await new Promise<void>((resolve, reject) => {
			image.onload = () => resolve();
			image.onerror = () => reject(new Error("无法读取这张图片"));
			image.src = url;
		});
		const width = image.naturalWidth || image.width;
		const height = image.naturalHeight || image.height;
		if (!width || !height) throw new Error("无法读取这张图片");
		// Draw immediately into a canvas so the blob URL can be released now.
		const canvas = document.createElement("canvas");
		canvas.width = width;
		canvas.height = height;
		canvas.getContext("2d")?.drawImage(image, 0, 0);
		return { image: canvas, width, height };
	} finally {
		URL.revokeObjectURL(url);
	}
}
