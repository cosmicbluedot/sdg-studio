import type { CSSProperties } from 'react';

interface BrandMarkProps {
  /**
   * Visual height in CSS pixels.
   * - Compact UI sizes (< 64px, e.g. top navbar): renders the straight, thick-stacked vector Talapatra emblem
   *   aligned to the pixel grid for crisp legibility on both Light and Dark themes.
   * - Hero sizes (>= 64px, e.g. Sign-In Gate): renders the full 14-layer sculptural horizontal Talapatra artwork
   *   with all 280 carved 8-bit ASCII bits ("SDG Studio: Synthetic Data Platform").
   */
  size?: number;
  variant?: 'auto' | 'icon' | 'hero';
  style?: CSSProperties;
}

const TALAPATRA_HERO_ASPECT = 560 / 187;
const TALAPATRA_ICON_ASPECT = 56 / 36;

export function BrandMark({ size = 28, variant = 'auto', style }: BrandMarkProps) {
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
      viewBox="0 0 56 36"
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
        <linearGradient id="sdg-tp-top" x1="5" y1="2" x2="51" y2="21" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#F8E2B4" />
          <stop offset="52%" stopColor="#DFB46C" />
          <stop offset="100%" stopColor="#C18E42" />
        </linearGradient>
        <linearGradient id="sdg-tp-l2" x1="5" y1="14" x2="51" y2="26" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#C49045" />
          <stop offset="100%" stopColor="#946626" />
        </linearGradient>
        <linearGradient id="sdg-tp-l3" x1="5" y1="20" x2="51" y2="31" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#996A27" />
          <stop offset="100%" stopColor="#6B4414" />
        </linearGradient>
        <linearGradient id="sdg-tp-bot" x1="5" y1="24" x2="51" y2="35" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#724A16" />
          <stop offset="100%" stopColor="#452909" />
        </linearGradient>
      </defs>

      {/* Straight horizontal thick 4-layer stacked palm-leaf bundle */}
      <rect x="5.5" y="16.5" width="45" height="17" rx="3.4" fill="url(#sdg-tp-bot)" />
      <rect x="5.5" y="13.3" width="45" height="17" rx="3.4" fill="#321C06" fillOpacity="0.72" />
      <rect x="5.5" y="12.0" width="45" height="17" rx="3.4" fill="url(#sdg-tp-l3)" />
      <rect x="5.5" y="8.8" width="45" height="17" rx="3.4" fill="#321C06" fillOpacity="0.72" />
      <rect x="5.5" y="7.5" width="45" height="17" rx="3.4" fill="url(#sdg-tp-l2)" />
      <rect x="5.5" y="4.3" width="45" height="17" rx="3.4" fill="#321C06" fillOpacity="0.65" />
      <rect
        x="5.5"
        y="2.8"
        width="45"
        height="17.2"
        rx="3.4"
        fill="url(#sdg-tp-top)"
        stroke="#6E4718"
        strokeOpacity="0.48"
        strokeWidth="0.9"
      />

      {/* Twin circular binding holes strictly outside text area */}
      <circle cx="11.2" cy="11.4" r="2.2" fill="#231407" />
      <circle cx="44.8" cy="11.4" r="2.2" fill="#231407" />

      {/* Twin woven binding cords wrapping cleanly around the full thick stack */}
      <path
        d="M11 11.4 H4.6 C3.8 11.4 3.8 12.4 3.8 14 V30.4 C3.8 31.8 4.7 32.6 6.2 32.6"
        stroke="#965B26"
        strokeWidth="2.35"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <path
        d="M10.8 11.4 H4.8 C4.3 11.4 4.2 12.3 4.2 13.8 V28.5"
        stroke="#E8BD7C"
        strokeWidth="0.9"
        strokeLinecap="round"
      />
      <path
        d="M45 11.4 H51.4 C52.2 11.4 52.2 12.4 52.2 14 V30.4 C52.2 31.8 51.3 32.6 49.8 32.6"
        stroke="#965B26"
        strokeWidth="2.35"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <path
        d="M45.2 11.4 H51.2 C51.7 11.4 51.8 12.3 51.8 13.8 V28.5"
        stroke="#E8BD7C"
        strokeWidth="0.9"
        strokeLinecap="round"
      />

      {/* Pixel-aligned horizontal carved binary: 0 1 0 1 / 1 0 1 0 */}
      <g stroke="#241506" strokeWidth="1.65" strokeLinecap="round" strokeLinejoin="round" fill="none">
        <rect x="17.4" y="6.0" width="3.4" height="4.4" rx="1.6" />
        <path d="M24.1 6.9 L25.2 6.0 V10.4" />
        <rect x="29.4" y="6.0" width="3.4" height="4.4" rx="1.6" />
        <path d="M36.1 6.9 L37.2 6.0 V10.4" />

        <path d="M18.0 13.5 L19.1 12.6 V17.0" />
        <rect x="23.4" y="12.6" width="3.4" height="4.4" rx="1.6" />
        <path d="M30.0 13.5 L31.1 12.6 V17.0" />
        <rect x="35.4" y="12.6" width="3.4" height="4.4" rx="1.6" />
      </g>
    </svg>
  );
}
