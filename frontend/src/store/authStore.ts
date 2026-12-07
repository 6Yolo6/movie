import { create } from 'zustand';
import { persist } from 'zustand/middleware';
import { registerAuthTokenGetter } from '../lib/api';

interface User {
    id: number;
    username: string;
    nickname?: string;
    role: string;
    email?: string | null;
    emailUpdatedAt?: string | null;
    emailChangeAvailableAt?: string | null;
    emailVerificationEnabled?: boolean;
}

interface AuthState {
    token: string | null;
    user: User | null;
    login: (token: string, user: User) => void;
    logout: () => void;
}

export const useAuthStore = create<AuthState>()(
    persist(
        (set) => ({
            token: null,
            user: null,
            login: (token, user) => set({ token, user }),
            logout: () => set({ token: null, user: null }),
        }),
        {
            name: 'auth-storage',
        }
    )
);

registerAuthTokenGetter(() => useAuthStore.getState().token);
