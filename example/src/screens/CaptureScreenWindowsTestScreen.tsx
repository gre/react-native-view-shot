import React, { useState } from 'react';
import {
  Alert,
  Modal,
  SafeAreaView,
  ScrollView,
  StyleSheet,
  Text,
  TouchableOpacity,
  View,
} from 'react-native';
import { Canvas, Circle } from '@shopify/react-native-skia';
import { captureScreen, MaskView } from 'react-native-view-shot';
import { PreviewContainer } from '../components/shared/PreviewContainer';

// Time for the alert or modal to finish its open animation before the capture.
const OPEN_DELAY_MS = 1000;

type Overlay = 'alert' | 'modal' | 'modal-skia';

const CaptureScreenWindowsTestScreen: React.FC = () => {
  const [modal, setModal] = useState<Overlay | null>(null);
  const [capturedUri, setCapturedUri] = useState<string | null>(null);

  const openAndCapture = (overlay: Overlay) => {
    setCapturedUri(null);
    if (overlay === 'alert') {
      Alert.alert('An alert', 'captureScreen should show this alert.', [
        { text: 'OK' },
      ]);
    } else {
      setModal(overlay);
    }
    setTimeout(async () => {
      try {
        setCapturedUri(await captureScreen({ format: 'png' }));
      } catch (error) {
        console.error('captureScreen failed', error);
      }
      setModal(null);
    }, OPEN_DELAY_MS);
  };

  return (
    <SafeAreaView style={styles.container}>
      <ScrollView contentContainerStyle={styles.content}>
        <Text style={styles.title}>captureScreen over an alert or a modal</Text>
        <Text style={styles.body}>
          Each button opens an alert or a modal, then calls captureScreen 1 s
          later. The capture should show what is on screen at that time, with
          each MaskView filled.
        </Text>
        <MaskView maskColor="#8E44AD" style={styles.secret}>
          <Text>Secret on the screen</Text>
        </MaskView>
        {(
          [
            ['alert', 'Alert.alert'],
            ['modal', 'Modal'],
            ['modal-skia', 'Modal with a Skia canvas'],
          ] as const
        ).map(([overlay, label]) => (
          <TouchableOpacity
            key={overlay}
            style={styles.button}
            onPress={() => openAndCapture(overlay)}
            testID={`open-${overlay}`}
          >
            <Text style={styles.buttonText}>{label}</Text>
          </TouchableOpacity>
        ))}
        {capturedUri && (
          <PreviewContainer
            capturedUri={capturedUri}
            title="captureScreen result:"
            imageWidth={200}
            imageHeight={430}
          />
        )}
      </ScrollView>
      <Modal
        transparent
        animationType="fade"
        visible={modal !== null}
        onRequestClose={() => setModal(null)}
      >
        <View style={styles.backdrop}>
          <View style={styles.card}>
            <Text style={styles.cardTitle}>A modal</Text>
            <Text style={styles.body}>
              captureScreen should show this card.
            </Text>
            <MaskView maskColor="#8E44AD" style={styles.secret}>
              <Text>Secret in the modal</Text>
            </MaskView>
            {modal === 'modal-skia' && (
              <Canvas style={styles.canvas}>
                <Circle cx={60} cy={60} r={50} color="#E67E22" />
              </Canvas>
            )}
          </View>
        </View>
      </Modal>
    </SafeAreaView>
  );
};

const styles = StyleSheet.create({
  container: { flex: 1, backgroundColor: '#D6EAF8' },
  content: { padding: 20, alignItems: 'center' },
  title: { fontSize: 20, fontWeight: '700', marginBottom: 8, color: '#1B4F72' },
  body: { fontSize: 14, color: '#333', textAlign: 'center', marginBottom: 16 },
  button: {
    backgroundColor: '#007AFF',
    borderRadius: 10,
    paddingVertical: 12,
    marginBottom: 10,
    alignSelf: 'stretch',
  },
  buttonText: { color: '#FFF', fontWeight: '600', textAlign: 'center' },
  backdrop: {
    flex: 1,
    justifyContent: 'center',
    alignItems: 'center',
    backgroundColor: 'rgba(0,0,0,0.5)',
  },
  card: {
    width: 280,
    padding: 20,
    borderRadius: 16,
    backgroundColor: '#FFF',
    alignItems: 'center',
  },
  cardTitle: { fontSize: 18, fontWeight: '700', marginBottom: 8 },
  canvas: { width: 120, height: 120 },
  secret: { padding: 8, marginBottom: 16 },
});

export default CaptureScreenWindowsTestScreen;
