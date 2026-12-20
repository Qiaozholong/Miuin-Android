package dev.miuin.preview;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * Pure-Java Binder IPC protocol between {@link SandboxClient} and {@link SandboxService}.
 * Avoids requiring an AIDL build step while keeping all calls asynchronous ({@link IBinder#FLAG_ONEWAY}).
 */
final class SandboxProtocol {

    static final String SERVICE_DESCRIPTOR = "dev.miuin.preview.ISandboxService";
    static final String CALLBACK_DESCRIPTOR = "dev.miuin.preview.ISandboxCallback";

    /** Client -> Service: run(id, code, inputJson, timeoutMs, callbackBinder). */
    static final int TX_RUN = IBinder.FIRST_CALL_TRANSACTION + 1;

    /** Client -> Service: cancel(id). */
    static final int TX_CANCEL = IBinder.FIRST_CALL_TRANSACTION + 2;

    /** Client -> Service: terminate isolated process immediately. */
    static final int TX_TERMINATE = IBinder.FIRST_CALL_TRANSACTION + 3;

    /** Service -> Client: onResult(id, resultJson, fatalProcessError). */
    static final int CB_ON_RESULT = IBinder.FIRST_CALL_TRANSACTION + 1;

    private SandboxProtocol() {
    }

    static void sendRun(
            IBinder service,
            String id,
            String code,
            String inputJson,
            long timeoutMs,
            IBinder callbackBinder
    ) throws RemoteException {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR);
            data.writeString(id);
            data.writeString(code);
            data.writeString(inputJson);
            data.writeLong(timeoutMs);
            data.writeStrongBinder(callbackBinder);
            boolean ok = service.transact(TX_RUN, data, null, IBinder.FLAG_ONEWAY);
            if (!ok) {
                throw new RemoteException("Sandbox service rejected TX_RUN");
            }
        } finally {
            data.recycle();
        }
    }

    static void sendCancel(IBinder service, String id) throws RemoteException {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR);
            data.writeString(id);
            service.transact(TX_CANCEL, data, null, IBinder.FLAG_ONEWAY);
        } finally {
            data.recycle();
        }
    }

    static void sendTerminate(IBinder service) throws RemoteException {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(SERVICE_DESCRIPTOR);
            service.transact(TX_TERMINATE, data, null, IBinder.FLAG_ONEWAY);
        } finally {
            data.recycle();
        }
    }

    static void sendResult(
            IBinder callback,
            String id,
            String resultJson,
            boolean fatalProcessError
    ) throws RemoteException {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
            data.writeString(id);
            data.writeString(resultJson);
            data.writeInt(fatalProcessError ? 1 : 0);
            callback.transact(CB_ON_RESULT, data, null, IBinder.FLAG_ONEWAY);
        } finally {
            data.recycle();
        }
    }
}
