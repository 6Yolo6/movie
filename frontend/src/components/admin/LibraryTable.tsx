'use client';

import { useState, type ReactNode } from 'react';
import { Alert, Button, Checkbox, Grid, Table } from 'antd';
import type { ColumnType, TableProps } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import styles from './LibraryTable.module.css';

function fieldOf<T extends object>(column: ColumnType<T>) {
    return String(column.dataIndex ?? column.key);
}

// These tables have flat fields. Keep the same links, formatters and actions in every view.
function renderCell<T extends object>(column: ColumnType<T>, row: T, index: number): ReactNode {
    const value = row[fieldOf(column) as keyof T];
    if (column.render) return column.render(value, row, index) as ReactNode;
    return typeof value === 'number' ? value : String(value ?? '—');
}

type RowProps<T extends object> = { row: T; columns: ColumnType<T>[]; index: number };

function Details<T extends object>({ row, columns, index }: RowProps<T>) {
    return <dl className={styles.details}>
        {columns.map(column => (
            <div key={fieldOf(column)}>
                <dt>{column.title as ReactNode}</dt>
                <dd>{renderCell(column, row, index)}</dd>
            </div>
        ))}
    </dl>;
}

function CompactRow<T extends object>({ row, columns, highlights, index }: RowProps<T> & { highlights: string[] }) {
    const { t } = useTranslation();
    const [expanded, setExpanded] = useState(false);
    const byField = new Map(columns.map(column => [fieldOf(column), column]));
    const title = byField.get(highlights[0]) ?? columns[0];
    const actions = byField.get('actions');
    const details = columns.filter(column => column !== title && column !== actions && !highlights.includes(fieldOf(column)));
    const summary = highlights.slice(1).map(field => {
        const column = byField.get(field);
        if (!column) return null;
        const value = renderCell(column, row, index);
        if (value == null || value === '-') return null;
        return <div key={field} data-field={field}>
            {typeof value === 'number' && <span className={styles.label}>{column.title as ReactNode} </span>}
            {value}
        </div>;
    });
    const buttons = actions && renderCell(actions, row, index);
    return (
        <div className={styles.row}>
            <div className={styles.title}>{renderCell(title, row, index)}</div>
            <div className={styles.summary}>{summary}</div>
            {buttons != null && buttons !== '-' && <div className={styles.actions}>{buttons}</div>}
            {details.length > 0 && <button type="button" className={styles.toggle} aria-expanded={expanded}
                onClick={() => setExpanded(value => !value)}>{expanded ? t('collapse') : t('filmTools.more')}</button>}
            {expanded && <Details row={row} columns={details} index={index} />}
        </div>
    );
}

type Props<T extends object> = TableProps<T> & {
    highlights: string[];
    primaryFields?: Record<string, string>;
    error?: string;
    retry?: () => void;
    columns: ColumnType<T>[];
};

export default function LibraryTable<T extends object>({ highlights, primaryFields, error, retry, columns, ...props }: Props<T>) {
    const { t } = useTranslation();
    const desktop = Grid.useBreakpoint().lg;
    const [showAll, setShowAll] = useState(false);
    if (error) return <Alert type="error" showIcon title={error}
        action={<Button onClick={retry}>{t('retry')}</Button>} />;
    if (!desktop) return (
        <Table<T> {...props} onRow={undefined} scroll={undefined} size="small" tableLayout="fixed"
            rowSelection={props.rowSelection && { ...props.rowSelection, columnWidth: 36 }}
            columns={[{ title: t('filmTools.details'), render: (_, row, index) => (
                <CompactRow row={row} index={index} columns={columns} highlights={highlights} />
            ) }]} />
    );
    if (!primaryFields) return <Table<T> {...props} columns={columns} />;
    const primary = Object.entries(primaryFields).flatMap(([field, width]) => {
        const column = columns.find(item => fieldOf(item) === field);
        return column ? [{ ...column, fixed: false, width }] : [];
    });
    const details = columns.filter(column => !(fieldOf(column) in primaryFields));
    const total = props.pagination && props.pagination.total;
    return (
        <>
            <div className={styles.view}>
                <span role="status">{!props.loading && typeof total === 'number' && t('adminTools.results', { count: total })}</span>
                <Checkbox checked={showAll} onChange={event => setShowAll(event.target.checked)}>
                    {t('adminTools.allColumns')}
                </Checkbox>
            </div>
            {showAll ? <Table<T> {...props} columns={columns} /> : (
                <Table<T> {...props} className={styles.primary} columns={primary} scroll={undefined} tableLayout="fixed"
                    expandable={{
                        columnWidth: 40,
                        expandedRowRender: (row, index) => <Details row={row} index={index} columns={details} />,
                    }} />
            )}
        </>
    );
}
