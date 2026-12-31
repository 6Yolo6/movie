'use client';

import { useState } from 'react';
import Image, { type ImageProps } from 'next/image';

const placeholder = '/poster-placeholder.svg';

type PosterProps = Omit<ImageProps, 'src' | 'onError'> & { src?: string | null };

export default function PosterImage({ src, alt, ...props }: PosterProps) {
    const [failed, setFailed] = useState<string>();
    const showPoster = src && src !== placeholder && src !== failed;

    return (
        <Image {...props} alt={alt} unoptimized src={showPoster ? src : placeholder}
            onError={showPoster ? () => setFailed(src) : undefined} />
    );
}
