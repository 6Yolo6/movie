import { useEffect, useState } from 'react';

// EmailVerificationService limits successful sends for the same purpose and address.
export default function useCodeCooldown(address?: string | null) {
    const [deadline, setDeadline] = useState<{ address: string; time: number }>();
    const [seconds, setSeconds] = useState(0);
    const target = address?.trim().toLowerCase() || '';
    useEffect(() => {
        if (!deadline) return;
        const timer = window.setInterval(() => {
            const remaining = Math.max(0, Math.ceil((deadline.time - Date.now()) / 1000));
            setSeconds(remaining);
            if (!remaining) window.clearInterval(timer);
        }, 1000);
        return () => window.clearInterval(timer);
    }, [deadline]);
    return {
        remaining: deadline?.address === target ? seconds : 0,
        sent() {
            setSeconds(60);
            setDeadline({ address: target, time: Date.now() + 60_000 });
        },
    };
}
