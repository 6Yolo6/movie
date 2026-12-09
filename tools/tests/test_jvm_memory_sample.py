import importlib.util
from pathlib import Path
import struct
import unittest


SPEC = importlib.util.spec_from_file_location('jvm_memory_sample', Path(__file__).resolve().parents[1] / 'maintenance/jvm_memory_sample.py')
JVM = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(JVM)


def perfdata(values, order='<'):
    entries = []
    for name, value in values:
        encoded_name = name.encode() + b'\0'
        data_offset = 20 + len(encoded_name)
        numeric = isinstance(value, int)
        data = struct.pack(order + 'q', value) if numeric else value.encode() + b'\0'
        entry = struct.pack(order + 'iiiBBBBi', data_offset + len(data), 20, 0 if numeric else len(data), ord('J' if numeric else 'B'), 0, 0, 0, data_offset)
        entries.append(entry + encoded_name + data)
    content = b''.join(entries)
    return bytes.fromhex('cafec0c0') + bytes([1 if order == '<' else 0, 2, 0, 1]) + struct.pack(order + 'iiqii', 32 + len(content), 0, 0, 32, len(entries)) + content


class JvmSharedCounterBoundaryTest(unittest.TestCase):
    def test_numeric_and_string_counters_work_for_both_byte_orders(self):
        for order in ('<', '>'):
            result = JVM.parse_perf(perfdata([('sun.os.hrt.frequency', 1_000_000_000), ('sun.gc.lastCause', 'G1 Periodic Collection')], order))
            self.assertEqual(1_000_000_000, result['sun.os.hrt.frequency'])
            self.assertEqual('G1 Periodic Collection', result['sun.gc.lastCause'])

    def test_vm_args_are_strictly_filtered_and_arbitrary_properties_are_absent(self):
        result = JVM.parse_perf(perfdata([('sun.os.hrt.frequency', 1), ('java.rt.vmArgs', '-Xmx512m -Dprivate.fixture=not-retained -XX:MaxHeapFreeRatio=30 -XX:+UseG1GC'), ('java.property.fixture', 'not-retained')]))
        self.assertEqual(['-Xmx512m', '-XX:MaxHeapFreeRatio=30', '-XX:+UseG1GC'], result['java.rt.vmArgs'])
        self.assertNotIn('java.property.fixture', result)
        self.assertNotIn('not-retained', str(result))

    def test_flag_like_substrings_and_invalid_memory_units_are_not_retained(self):
        result = JVM.parse_perf(perfdata([('sun.os.hrt.frequency', 1),
                                         ('java.rt.vmArgs', '-Dfixture=-Xmx512m -Xmx512mprivate -XX:MinHeapFreeRatio=30private -Xss512k -XX:+ExitOnOutOfMemoryError')]))
        self.assertEqual(['-Xss512k', '-XX:+ExitOnOutOfMemoryError'], result['java.rt.vmArgs'])

    def test_class_space_is_reported_as_subset_not_added_to_metaspace(self):
        counters = {'sun.os.hrt.frequency': 1000, 'sun.os.hrt.ticks': 2000,
                    'sun.gc.generation.0.space.0.used': 10, 'sun.gc.generation.0.space.0.capacity': 20,
                    'sun.gc.generation.1.space.0.used': 30, 'sun.gc.generation.1.space.0.capacity': 80,
                    'sun.gc.metaspace.used': 100, 'sun.gc.metaspace.capacity': 120,
                    'sun.gc.compressedclassspace.used': 15, 'sun.gc.lastCause': 'G1 Periodic Collection',
                    'sun.gc.collector.0.name': 'G1 full collection pauses', 'sun.gc.collector.0.invocations': 2,
                    'sun.gc.collector.0.time': 250}
        result = JVM.memory_summary(counters)
        self.assertEqual(40, result['heapUsedBytes'])
        self.assertEqual(100, result['heapCommittedBytes'])
        self.assertEqual(120, result['metaspaceCommittedBytes'])
        self.assertEqual(15, result['compressedClassSpaceUsedBytes'])
        self.assertEqual(0.25, result['collectors'][0]['pauseSeconds'])

    def test_compilation_counters_are_selected_without_compiler_method_or_properties(self):
        result = JVM.parse_perf(perfdata([('sun.os.hrt.frequency', 1000), ('sun.ci.totalCompiles', 20),
                                         ('java.ci.totalTime', 250), ('sun.ci.lastMethod', 'not-retained'),
                                         ('java.property.fixture', 'not-retained')]))
        self.assertEqual(20, result['sun.ci.totalCompiles'])
        self.assertEqual(250, result['java.ci.totalTime'])
        self.assertNotIn('not-retained', str(result))

    def test_truncated_inaccessible_duplicate_or_overflowing_input_is_rejected(self):
        original = perfdata([('sun.os.hrt.frequency', 1)])
        for broken in (b'bad', original[:-1], original[:7] + b'\0' + original[8:], original[:12] + struct.pack('<i', 1) + original[16:],
                       perfdata([('sun.os.hrt.frequency', 1), ('sun.os.hrt.frequency', 2)])):
            with self.assertRaises(ValueError):
                JVM.parse_perf(broken)


if __name__ == '__main__':
    unittest.main()
