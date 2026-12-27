// Real Pi Roam app icons for the built-in apps that appear on Home.
//
// These are the exact icon components Pi Roam 1.12.0's app registry renders in
// real Pi Home (`CodeIcon` for pi.coding.app from @earendil-works/pi-roam/dist/plugins/coding/web.js,
// `SettingsIcon` for pi.home.settings from home/web.tsx). Geometry and the createIcon wrapper are
// copied verbatim from the installed @earendil-works/elanor-icons-react@0.1.0 (Apache-2.0,
// Material Symbols by Google) so the standalone desktop's built-in icons match Pi Home pixel-for-pixel.
// Third-party apps get the Launcher's own first-character fallback when their icon component is not
// available offline; actual Pi Home renders their real plugin icons after takeover.

import { forwardRef, type ReactNode, type SVGProps } from "react";

type IconProps = Omit<SVGProps<SVGSVGElement>, "children"> & {
	readonly size?: number;
	readonly children?: ReactNode;
};

function createIcon(displayName: string, viewBox: string, d: string) {
	const Icon = forwardRef<SVGSVGElement, IconProps>(function ElanorIcon({ size = 20, children, ...props }, ref) {
		const named = props["aria-label"] != null || props["aria-labelledby"] != null;
		return (
			<svg
				{...props}
				ref={ref}
				xmlns="http://www.w3.org/2000/svg"
				width={props.width ?? size}
				height={props.height ?? size}
				viewBox={viewBox}
				fill="currentColor"
				role={props.role ?? (named ? "img" : undefined)}
				aria-hidden={props["aria-hidden"] ?? (named ? undefined : true)}
				focusable={props.focusable ?? "false"}
			>
				<path d={d} />
				{children}
			</svg>
		);
	});
	Icon.displayName = displayName;
	return Icon;
}

export const CodeIcon = createIcon(
	"CodeIcon",
	"0 -960 960 960",
	"M336-240 96-480l240-240 51 51-189 189 189 189-51 51Zm288 0-51-51 189-189-189-189 51-51 240 240-240 240Z",
);

export const SettingsIcon = createIcon(
	"SettingsIcon",
	"0 -960 960 960",
	"m403-96-22-114q-23-9-44.5-21T296-259l-110 37-77-133 87-76q-2-12-3-24t-1-25q0-13 1-25t3-24l-87-76 77-133 110 37q19-16 40.5-28t44.5-21l22-114h154l22 114q23 9 44.5 21t40.5 28l110-37 77 133-87 76q2 12 3 24t1 25q0 13-1 25t-3 24l87 76-77 133-110-37q-19 16-40.5 28T579-210L557-96H403Zm59-72h36l19-99q38-7 71-26t57-48l96 32 18-30-76-67q6-17 9.5-35.5T696-480q0-20-3.5-38.5T683-554l76-67-18-30-96 32q-24-29-57-48t-71-26l-19-99h-36l-19 99q-38 7-71 26t-57 48l-96-32-18 30 76 67q-6 17-9.5 35.5T264-480q0 20 3.5 38.5T277-406l-76 67 18 30 96-32q24 29 57 48t71 26l19 99Zm18-168q60 0 102-42t42-102q0-60-42-102t-102-42q-60 0-102 42t-42 102q0 60 42 102t102 42Zm0-144Z",
);

export const AppsIcon = createIcon(
	"AppsIcon",
	"0 -960 960 960",
	"M263.79-192Q234-192 213-213.21t-21-51Q192-294 213.21-315t51-21Q294-336 315-314.79t21 51Q336-234 314.79-213t-51 21Zm216 0Q450-192 429-213.21t-21-51Q408-294 429.21-315t51-21Q510-336 531-314.79t21 51Q552-234 530.79-213t-51 21Zm216 0Q666-192 645-213.21t-21-51Q624-294 645.21-315t51-21Q726-336 747-314.79t21 51Q768-234 746.79-213t-51 21Zm-432-216Q234-408 213-429.21t-21-51Q192-510 213.21-531t51-21Q294-552 315-530.79t21 51Q336-450 314.79-429t-51 21Zm216 0Q450-408 429-429.21t-21-51Q408-510 429.21-531t51-21Q510-552 531-530.79t21 51Q552-450 530.79-429t-51 21Zm216 0Q666-408 645-429.21t-21-51Q624-510 645.21-531t51-21Q726-552 747-530.79t21 51Q768-450 746.79-429t-51 21Zm-432-216Q234-624 213-645.21t-21-51Q192-726 213.21-747t51-21Q294-768 315-746.79t21 51Q336-666 314.79-645t-51 21Zm216 0Q450-624 429-645.21t-21-51Q408-726 429.21-747t51-21Q510-768 531-746.79t21 51Q552-666 530.79-645t-51 21Zm216 0Q666-624 645-645.21t-21-51Q624-726 645.21-747t51-21Q726-768 747-746.79t21 51Q768-666 746.79-645t-51 21Z",
);
