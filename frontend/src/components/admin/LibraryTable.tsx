'use client';

import { useState } from 'react';
import { Alert, Button, Grid, Table } from 'antd';
import type { ColumnsType, ColumnType, TableProps } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import styles from './LibraryTable.module.css';

type Row = object;

// On phones keep the same actions and field renderers as the desktop table.
function CompactRow<T extends Row>({ row, columns, highlights }: {
    row: T; columns: ColumnType<T>[]; highlights: string[];
}) {
    const { t } = useTranslation();
    const [expanded, setExpanded] = useState(false);
    const cells = columns.map(column => {
        const field = String(column.dataIndex ?? column.key);
        const raw = row[field as keyof T];
        const value = column.render ? column.render(raw, row, 0) as React.ReactNode : String(raw ?? '—');
        return { field, value, title: column.title as React.ReactNode };
    });
    const title = cells.find(cell => cell.field === highlights[0]) ?? cells[0];
    const actions = cells.find(cell => cell.field === 'actions');
    const summary = highlights.slice(1).flatMap(field => cells.filter(cell => cell.field === field && cell.value != null && cell.value !== '-'));
    const details = cells.filter(cell => cell !== title && cell !== actions && !highlights.includes(cell.field));
    return (
        <div className={styles.row}>
            <div className={styles.title}>{title.value}</div>
            {summary.length > 0 && <div className={styles.summary}>
                {summary.map(cell => (
                    <div key={cell.field} data-field={cell.field}>
                        {typeof cell.value === 'number' && <span className={styles.label}>{cell.title} </span>}
                        {cell.value}
                    </div>
                ))}
            </div>}
            {actions && actions.value != null && actions.value !== '-' && <div className={styles.actions}>{actions.value}</div>}
            {details.length > 0 && <button type="button" className={styles.toggle} aria-expanded={expanded}
                onClick={() => setExpanded(value => !value)}>{expanded ? t('collapse') : t('filmTools.more')}</button>}
            {expanded && <dl>{details.map(cell => (
                <div key={cell.field}><dt>{cell.title}</dt><dd>{cell.value}</dd></div>
            ))}</dl>}
        </div>
    );
}

type Props<T extends Row> = TableProps<T> & {
    highlights: string[];
    error?: string;
    retry?: () => void;
    columns: ColumnsType<T>;
};

export default function LibraryTable<T extends Row>({ highlights, error, retry, columns, ...props }: Props<T>) {
    const { t } = useTranslation();
    const desktop = Grid.useBreakpoint().lg;
    if (error) return <Alert type="error" showIcon title={error}
        action={<Button onClick={retry}>{t('retry')}</Button>} />;
    if (desktop) return <Table<T> {...props} columns={columns} />;
    return (
        <Table<T> {...props} onRow={undefined} scroll={undefined} size="small" tableLayout="fixed"
            rowSelection={props.rowSelection && { ...props.rowSelection, columnWidth: 32 }}
            columns={[{ title: t('filmTools.details'), render: (_, row) => (
                <CompactRow row={row} columns={columns} highlights={highlights} />
            ) }]} />
    );
}
