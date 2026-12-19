import type { CSSProperties } from 'react';

interface BrandMarkProps {
  /**
   * Visual height in CSS pixels.
   * - Compact UI sizes (< 64px, e.g. top navbar): renders the razor-sharp vector Talapatra emblem
   *   that stays crisp and legible down to 16–36px on both Light and Dark themes.
   * - Hero sizes (>= 64px, e.g. Sign-In Gate): renders the full 14-layer sculptural Talapatra artwork
   *   with all 280 carved 8-bit ASCII bits ("SDG Studio: Synthetic Data Platform").
   */
  size?: number;
  variant?: 'auto' | 'icon' | 'hero';
  style?: CSSProperties;
}

const TALAPATRA_HERO_ASPECT = 906 / 632;
const TALAPATRA_ICON_ASPECT = 46 / 34;

export function BrandMark({ size = 30, variant = 'auto', style }: BrandMarkProps) {
  const showHero = variant === 'hero' || (variant === 'auto' && size >= 64);

  if (showHero) {
    const width = Math.round(size * TALAPATRA_HERO_ASPECT);
    return (
      <img
        src="/talapatra-logo.png"
        width={width}
        height={size}
        alt=""
        aria-hidden="true"
        draggable={false}
        decoding="async"
        style={{
          display: 'block',
          flexShrink: 0,
          objectFit: 'contain',
          filter: 'drop-shadow(0 2px 6px rgba(0, 0, 0, 0.16))',
          ...style,
        }}
      />
    );
  }

  const width = Math.round(size * TALAPATRA_ICON_ASPECT);
  return (
    <svg
      width={width}
      height={size}
      viewBox="0 0 60 44"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      aria-hidden="true"
      style={{
        display: 'block',
        flexShrink: 0,
        filter: 'drop-shadow(0 1px 1.5px rgba(0, 0, 0, 0.14))',
        ...style,
      }}
    >
      <defs>
        <linearGradient id="sdg-tp-top" x1="6" y1="8" x2="54" y2="28" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#F8E2B4" />
          <stop offset="52%" stopColor="#DFB46C" />
          <stop offset="100%" stopColor="#C18E42" />
        </linearGradient>
        <linearGradient id="sdg-tp-mid" x1="6" y1="20" x2="54" y2="38" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#B6833A" />
          <stop offset="100%" stopColor="#85581F" />
        </linearGradient>
        <linearGradient id="sdg-tp-bot" x1="6" y1="26" x2="54" y2="42" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#865820" />
          <stop offset="100%" stopColor="#52330E" />
        </linearGradient>
      </defs>

      <g transform="rotate(-17 30 22)">
        {/* Stacked palm-leaf folio layers */}
        <rect x="6" y="18.5" width="48" height="17" rx="3.4" fill="url(#sdg-tp-bot)" />
        <rect x="6" y="14.5" width="48" height="17" rx="3.4" fill="url(#sdg-tp-mid)" />
        <rect x="6" y="11.4" width="48" height="17" rx="3.4" fill="#3E2509" fillOpacity="0.55" />
        <rect
          x="6"
          y="10"
          width="48"
          height="17"
          rx="3.4"
          fill="url(#sdg-tp-top)"
          stroke="#6E4718"
          strokeOpacity="0.45"
          strokeWidth="0.9"
        />

        {/* Twin circular binding holes outside text area */}
        <circle cx="12" cy="18.5" r="2.25" fill="#231407" />
        <circle cx="48" cy="18.5" r="2.25" fill="#231407" />

        {/* Twin woven binding cords wrapping around both ends of the stack */}
        <path
          d="M11.8 18.5 H5.2 C4.4 18.5 4.4 19.5 4.4 21 V32.2 C4.4 33.6 5.3 34.3 6.8 34.3"
          stroke="#965B26"
          strokeWidth="2.4"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
        <path
          d="M11.6 18.5 H5.4 C4.9 18.5 4.8 19.4 4.8 20.8 V30.5"
          stroke="#E8BD7C"
          strokeWidth="0.95"
          strokeLinecap="round"
        />
        <path
          d="M48.2 18.5 H54.8 C55.6 18.5 55.6 19.5 55.6 21 V32.2 C55.6 33.6 54.7 34.3 53.2 34.3"
          stroke="#965B26"
          strokeWidth="2.4"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
        <path
          d="M48.4 18.5 H54.6 C55.1 18.5 55.2 19.4 55.2 20.8 V30.5"
          stroke="#E8BD7C"
          strokeWidth="0.95"
          strokeLinecap="round"
        />

        {/* Column-aligned crisp geometric carved binary: 0 1 0 1 / 1 0 1 0 */}
        <g stroke="#241506" strokeWidth="1.65" strokeLinecap="round" strokeLinejoin="round" fill="none">
          <rect x="19" y="13.1" width="3.5" height="4.4" rx="1.65" />
          <path d="M25.85 14.0 L26.95 13.1 V17.5" />
          <rect x="31.4" y="13.1" width="3.5" height="4.4" rx="1.65" />
          <path d="M38.25 14.0 L39.35 13.1 V17.5" />

          <path d="M19.65 20.6 L20.75 19.7 V24.1" />
          <rect x="25.2" y="19.7" width="3.5" height="4.4" rx="1.65" />
          <path d="M32.05 20.6 L33.15 19.7 V24.1" />
          <rect x="37.6" y="19.7" width="3.5" height="4.4" rx="1.65" />
        </g>
      </g>
    </svg>
  );
}
