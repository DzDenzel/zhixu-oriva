export type NavIconName =
  | 'today'
  | 'plans'
  | 'schedules'
  | 'rhythm'
  | 'journal'
  | 'devices'
  | 'plugins';

export interface BrandMarkProps {
  idPrefix?: string;
  className?: string;
}

/**
 * 知序 ORIVA 正版双弧玉印矢量徽标
 * 1:1 转译自 Android ic_launcher_foreground.xml + ic_launcher_background.xml + brand_visual.xml
 * 严格零内联 style=""，纯 SVG 几何与渐变属性，100% 兼容 strict CSP。
 */
export function BrandMark({ idPrefix = 'oriva-brand', className = 'brand-mark-svg' }: BrandMarkProps) {
  const bgId = `${idPrefix}-bg`;
  const jadeId = `${idPrefix}-jade`;
  return (
    <svg
      class={className}
      viewBox="12 12 84 84"
      focusable="false"
      aria-hidden="true"
    >
      <defs>
        <linearGradient id={bgId} x1="12" y1="12" x2="96" y2="96" gradientUnits="userSpaceOnUse">
          <stop offset="0" stop-color="#E2EBDF" />
          <stop offset="0.5" stop-color="#FFFAF1" />
          <stop offset="1" stop-color="#FDE7C8" />
        </linearGradient>
        <linearGradient id={jadeId} x1="54" y1="29" x2="54" y2="79" gradientUnits="userSpaceOnUse">
          <stop offset="0" stop-color="#85AD93" />
          <stop offset="1" stop-color="#3F765A" />
        </linearGradient>
      </defs>
      <rect x="12" y="12" width="84" height="84" rx="20" fill={`url(#${bgId})`} />
      <path
        fill="#779985"
        d="M47,27 C18,32 18,76 47,81 C25,69 25,39 47,27 Z M61,27 C90,32 90,76 61,81 C83,69 83,39 61,27 Z"
      />
      <path
        fill={`url(#${jadeId})`}
        d="M54,29 C43,29 43,45 49,51 C40,45 31,50 33,59 C35,67 46,66 51,61 C45,70 49,81 57,79 C67,77 65,65 59,58 C69,64 77,59 75,51 C73,43 63,45 60,39 C59,33 58,29 54,29 Z"
      />
    </svg>
  );
}

/**
 * 知行助理徽标（对齐 UI 设计规范 §4 AssistantMark：朱→琥珀渐变方印 + 白色上扬弧与一点）
 */
export function ZhixingMark({ idPrefix = 'zhixing-mark' }: { idPrefix?: string }) {
  const gradId = `${idPrefix}-grad`;
  return (
    <svg class="zhixing-mark-svg" viewBox="0 0 28 28" focusable="false" aria-hidden="true">
      <defs>
        <linearGradient id={gradId} x1="0" y1="0" x2="28" y2="28" gradientUnits="userSpaceOnUse">
          <stop offset="0" stop-color="#C8412B" />
          <stop offset="1" stop-color="#C98A36" />
        </linearGradient>
      </defs>
      <rect width="28" height="28" rx="8.4" fill={`url(#${gradId})`} />
      <path
        d="M7.5 19.5C11.2 17.8 15.8 14.5 20.5 9.2"
        fill="none"
        stroke="#FAF7F1"
        stroke-width="2.1"
        stroke-linecap="round"
      />
      <circle cx="13.8" cy="10.2" r="2.1" fill="#FAF7F1" />
    </svg>
  );
}

/**
 * 侧栏 7 枚统一 1.5px 几何线性导航图标（viewBox="0 0 24 24"，stroke="currentColor"，零内联 style）
 */
export function NavIcon({ name }: { name: NavIconName }) {
  switch (name) {
    case 'today':
      return (
        <svg
          class="nav-icon-svg"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
          focusable="false"
          aria-hidden="true"
        >
          <circle cx="12" cy="12" r="8.5" />
          <path d="M12 7.5V12l3 2" />
          <path d="M12 3.5v1.4M12 19.1v1.4M3.5 12h1.4M19.1 12h1.4" />
        </svg>
      );
    case 'plans':
      return (
        <svg
          class="nav-icon-svg"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
          focusable="false"
          aria-hidden="true"
        >
          <rect x="4" y="4.5" width="16" height="15" rx="2.5" />
          <path d="M8 9.5h8M8 13.5h5M8 17h3" />
          <path d="m14.8 15.2 1.2 1.2 2.4-2.4" />
        </svg>
      );
    case 'schedules':
      return (
        <svg
          class="nav-icon-svg"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
          focusable="false"
          aria-hidden="true"
        >
          <rect x="3.5" y="5" width="17" height="15.5" rx="2.5" />
          <path d="M8 3.5v3M16 3.5v3M3.5 9.5h17" />
          <path d="M8.5 14h2M13.5 14h2M8.5 17.2h2" />
        </svg>
      );
    case 'rhythm':
      return (
        <svg
          class="nav-icon-svg"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
          focusable="false"
          aria-hidden="true"
        >
          <path d="M4 19.5h16" />
          <path d="M7.5 19.5v-5.5M12 19.5V7.5M16.5 19.5v-8.5" />
          <circle cx="7.5" cy="12" r="0.8" />
          <circle cx="12" cy="5.5" r="0.8" />
          <circle cx="16.5" cy="9" r="0.8" />
        </svg>
      );
    case 'journal':
      return (
        <svg
          class="nav-icon-svg"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
          focusable="false"
          aria-hidden="true"
        >
          <path d="M6.5 4h10A2 2 0 0 1 18.5 6v12a2 2 0 0 1-2 2h-10a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2Z" />
          <path d="M8.5 4v16" />
          <path d="M11.5 9h4M11.5 12.5h3.5M11.5 16h2.5" />
        </svg>
      );
    case 'devices':
      return (
        <svg
          class="nav-icon-svg"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
          focusable="false"
          aria-hidden="true"
        >
          <path d="M13.5 15.5H5a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2h11a2 2 0 0 1 2 2v2" />
          <path d="M7.5 19h5M10 15.5V19" />
          <rect x="14.5" y="10" width="6.5" height="10.5" rx="1.5" />
          <path d="M17.2 18h1.1" />
        </svg>
      );
    case 'plugins':
      return (
        <svg
          class="nav-icon-svg"
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          stroke-width="1.5"
          stroke-linecap="round"
          stroke-linejoin="round"
          focusable="false"
          aria-hidden="true"
        >
          <path d="M12 3.5 19 7.5v9L12 20.5 5 16.5v-9L12 3.5Z" />
          <path d="M12 12 19 7.5M12 12 5 7.5M12 12v8.5" />
        </svg>
      );
  }
}
