import { BellOutlined, CloudUploadOutlined, DesktopOutlined, HeartOutlined, MailOutlined, UserOutlined } from '@ant-design/icons';
import type { TFunction } from 'i18next';

export function accountLinks(t: TFunction, role?: string) {
    return [
        { href: '/profile', label: t('myProfile'), icon: <UserOutlined /> },
        { href: '/favorites', label: t('myFavorites'), icon: <HeartOutlined /> },
        { href: '/notifications', label: t('notifications'), icon: <BellOutlined /> },
        ...(role === 'ADMIN' || role === 'PUBLISHER'
            ? [{ href: '/my-resources', label: t('myResources'), icon: <CloudUploadOutlined /> }] : []),
        { href: '/devices', label: t('loginDevices'), icon: <DesktopOutlined /> },
        { href: '/invitations', label: t('invitationTitle'), icon: <MailOutlined /> },
    ];
}
