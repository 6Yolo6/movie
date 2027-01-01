import { ArrowUpOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import styles from './Conversation.module.css';

export default function QueryExamples({ examples, choose }: {
    examples: [label: string, text: string][];
    choose: (text: string) => void;
}) {
    const { t } = useTranslation();
    return (
        <div className={styles.examples} role="group" aria-label={t('discovery.examples')}>
            {examples.map(([label, example]) => (
                <button key={label} type="button" onClick={() => choose(example)}
                    aria-label={t('discovery.prefill', { example })}>
                    <span>{label}</span>
                    <strong>{example}</strong>
                    <ArrowUpOutlined rotate={-45} aria-hidden />
                </button>
            ))}
        </div>
    );
}
