package com.hewei.hukori.ipc;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

/** Older generated AIDL proxies ignore transact(false); negotiate without reading an empty reply. */
public final class InputPeerProtocol {
    private InputPeerProtocol() {}
    public static IHukoriInputPeer resolve(IHukoriScreenPeer peer) throws RemoteException {
        IBinder binder = peer.asBinder();
        IInterface local = binder.queryLocalInterface(IHukoriScreenPeer.DESCRIPTOR);
        if (local instanceof IHukoriScreenPeer) {
            try { return ((IHukoriScreenPeer) local).getInputPeer(); }
            catch (AbstractMethodError oldPeer) { return null; }
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IHukoriScreenPeer.DESCRIPTOR);
            if (!binder.transact(IHukoriScreenPeer.Stub.TRANSACTION_getInputPeer, data, reply, 0)) return null;
            reply.readException();
            return IHukoriInputPeer.Stub.asInterface(reply.readStrongBinder());
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
