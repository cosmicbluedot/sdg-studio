import type { CSSProperties } from 'react';

interface BrandMarkProps {
  /** Visual height in CSS pixels; width scales proportionally to the Talapatra natural aspect ratio (1.43:1). */
  size?: number;
  style?: CSSProperties;
}

const TALAPATRA_ASPECT_RATIO = 906 / 632;

/**
 * SDG Studio Talapatra logomark: stacked dried palm-leaf manuscript bound with rustic jute twine
 * and carved with 8-bit binary ("SDG Studio: Synthetic Data Platform").
 */
export function BrandMark({ size = 32, style }: BrandMarkProps) {
  const width = Math.round(size * TALAPATRA_ASPECT_RATIO);
  const useCompact = size <= 44;

  return (
    <img
      src={useCompact ? '/talapatra-logo-sm.png' : '/talapatra-logo.png'}
      srcSet={useCompact ? '/talapatra-logo-sm.png 1x, /talapatra-logo.png 2x' : undefined}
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
        filter: 'drop-shadow(0 1px 2px rgba(0, 0, 0, 0.16))',
        ...style,
      }}
    />
  );
}
