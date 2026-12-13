#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
extern int64_t h_open(const char*);
extern int64_t h_close(uint64_t);
extern int64_t h_begin(uint64_t,int);
extern int64_t h_end(uint64_t,int);
extern int64_t h_put(uint64_t,const uint8_t*,size_t,const uint8_t*,size_t,int);
typedef void (*sink_fn)(void*,const uint8_t*,size_t,const uint8_t*,size_t);
extern int64_t h_get(uint64_t,const uint8_t*,size_t,sink_fn,void*);
extern int64_t h_scan(uint64_t,const uint8_t*,size_t,const uint8_t*,size_t,size_t,sink_fn,void*);
static int checked(JNIEnv* e,int64_t rc){if(rc>=0)return 1;char msg[80];snprintf(msg,sizeof(msg),"LMDB error %lld",(long long)rc);(*e)->ThrowNew(e,(*e)->FindClass(e,"java/lang/IllegalStateException"),msg);return 0;}
JNIEXPORT jlong JNICALL Java_com_hewei_hukori_store_NativeLmdb_open(JNIEnv* e,jobject o,jstring p){const char*s=(*e)->GetStringUTFChars(e,p,0);int64_t r=h_open(s);(*e)->ReleaseStringUTFChars(e,p,s);return checked(e,r)?r:0;}
JNIEXPORT void JNICALL Java_com_hewei_hukori_store_NativeLmdb_close(JNIEnv* e,jobject o,jlong id){checked(e,h_close(id));}
JNIEXPORT jlong JNICALL Java_com_hewei_hukori_store_NativeLmdb_begin(JNIEnv* e,jobject o,jlong id,jboolean w){int64_t r=h_begin(id,w);return checked(e,r)?r:0;}
JNIEXPORT void JNICALL Java_com_hewei_hukori_store_NativeLmdb_end(JNIEnv* e,jobject o,jlong id,jboolean c){checked(e,h_end(id,c));}
JNIEXPORT void JNICALL Java_com_hewei_hukori_store_NativeLmdb_put(JNIEnv* e,jobject o,jlong id,jbyteArray k,jbyteArray v){jbyte*kb=(*e)->GetByteArrayElements(e,k,0);jbyte*vb=v?(*e)->GetByteArrayElements(e,v,0):NULL;int64_t r=h_put(id,(uint8_t*)kb,(*e)->GetArrayLength(e,k),(uint8_t*)vb,v?(*e)->GetArrayLength(e,v):0,v==NULL);if(vb)(*e)->ReleaseByteArrayElements(e,v,vb,JNI_ABORT);(*e)->ReleaseByteArrayElements(e,k,kb,JNI_ABORT);checked(e,r);}
struct output {JNIEnv*e;jobjectArray rows;jbyteArray value;int count;};
static jbyteArray bytes(JNIEnv*e,const uint8_t*p,size_t n){jbyteArray a=(*e)->NewByteArray(e,n);if(a)(*e)->SetByteArrayRegion(e,a,0,n,(jbyte*)p);return a;}
static void one(void*ctx,const uint8_t*k,size_t kn,const uint8_t*v,size_t vn){struct output*s=ctx;s->value=bytes(s->e,v,vn);}
static void row(void*ctx,const uint8_t*k,size_t kn,const uint8_t*v,size_t vn){struct output*s=ctx;JNIEnv*e=s->e;jbyteArray key=bytes(e,k,kn),value=bytes(e,v,vn);(*e)->SetObjectArrayElement(e,s->rows,s->count++,key);(*e)->SetObjectArrayElement(e,s->rows,s->count++,value);(*e)->DeleteLocalRef(e,key);(*e)->DeleteLocalRef(e,value);}
JNIEXPORT jbyteArray JNICALL Java_com_hewei_hukori_store_NativeLmdb_get(JNIEnv* e,jobject o,jlong id,jbyteArray k){jbyte*kb=(*e)->GetByteArrayElements(e,k,0);struct output s={.e=e};int64_t r=h_get(id,(uint8_t*)kb,(*e)->GetArrayLength(e,k),one,&s);(*e)->ReleaseByteArrayElements(e,k,kb,JNI_ABORT);return checked(e,r)?s.value:NULL;}
JNIEXPORT jobjectArray JNICALL Java_com_hewei_hukori_store_NativeLmdb_scan(JNIEnv*e,jobject o,jlong id,jbyteArray p,jbyteArray a,jint limit){if(limit<1||limit>10000){checked(e,-1);return NULL;}jbyte*pb=(*e)->GetByteArrayElements(e,p,0);jbyte*ab=(*e)->GetByteArrayElements(e,a,0);jclass cls=(*e)->FindClass(e,"[B");struct output s={.e=e,.rows=(*e)->NewObjectArray(e,limit*2,cls,NULL)};int64_t r=h_scan(id,(uint8_t*)pb,(*e)->GetArrayLength(e,p),(uint8_t*)ab,(*e)->GetArrayLength(e,a),limit,row,&s);(*e)->ReleaseByteArrayElements(e,p,pb,JNI_ABORT);(*e)->ReleaseByteArrayElements(e,a,ab,JNI_ABORT);return checked(e,r)?s.rows:NULL;}

extern int64_t h_fast_begin(uint64_t,int);
extern int64_t h_fast_end(uint64_t,int);
extern int64_t h_fast_get(uint64_t,const uint8_t*,size_t,sink_fn,void*);
extern int64_t h_fast_scan(uint64_t,const uint8_t*,size_t,const uint8_t*,size_t,size_t,sink_fn,void*);
extern int64_t h_fast_batch(uint64_t,const uint8_t*,size_t);
JNIEXPORT jlong JNICALL Java_com_hewei_hukori_store_BatchLmdb_begin(JNIEnv*e,jobject o,jlong id,jboolean w){int64_t r=h_fast_begin(id,w);return checked(e,r)?r:0;}
JNIEXPORT void JNICALL Java_com_hewei_hukori_store_BatchLmdb_end(JNIEnv*e,jobject o,jlong id,jboolean c){checked(e,h_fast_end(id,c));}
JNIEXPORT void JNICALL Java_com_hewei_hukori_store_BatchLmdb_apply(JNIEnv*e,jobject o,jlong id,jbyteArray data){jbyte*b=(*e)->GetByteArrayElements(e,data,0);if(!b)return;int64_t r=h_fast_batch(id,(uint8_t*)b,(*e)->GetArrayLength(e,data));(*e)->ReleaseByteArrayElements(e,data,b,JNI_ABORT);checked(e,r);}
static void fast_one(void*ctx,const uint8_t*k,size_t kn,const uint8_t*v,size_t vn){struct output*s=ctx;if(!(*s->e)->ExceptionCheck(s->e))one(ctx,k,kn,v,vn);}
static void fast_row(void*ctx,const uint8_t*k,size_t kn,const uint8_t*v,size_t vn){struct output*s=ctx;JNIEnv*e=s->e;if((*e)->ExceptionCheck(e))return;jbyteArray key=bytes(e,k,kn);if(!key)return;jbyteArray value=bytes(e,v,vn);if(!value){(*e)->DeleteLocalRef(e,key);return;}(*e)->SetObjectArrayElement(e,s->rows,s->count++,key);(*e)->SetObjectArrayElement(e,s->rows,s->count++,value);(*e)->DeleteLocalRef(e,key);(*e)->DeleteLocalRef(e,value);}
JNIEXPORT jbyteArray JNICALL Java_com_hewei_hukori_store_BatchLmdb_get(JNIEnv*e,jobject o,jlong id,jbyteArray k){jbyte*b=(*e)->GetByteArrayElements(e,k,0);if(!b)return NULL;struct output s={.e=e};int64_t r=h_fast_get(id,(uint8_t*)b,(*e)->GetArrayLength(e,k),fast_one,&s);(*e)->ReleaseByteArrayElements(e,k,b,JNI_ABORT);return checked(e,r)?s.value:NULL;}
JNIEXPORT jobjectArray JNICALL Java_com_hewei_hukori_store_BatchLmdb_getMany(JNIEnv*e,jobject o,jlong id,jobjectArray keys){jsize n=(*e)->GetArrayLength(e,keys);if(n>200){checked(e,-1);return NULL;}jclass cls=(*e)->FindClass(e,"[B");jobjectArray result=(*e)->NewObjectArray(e,n,cls,NULL);if(!result)return NULL;for(jsize i=0;i<n;i++){jbyteArray key=(*e)->GetObjectArrayElement(e,keys,i);jbyteArray value=Java_com_hewei_hukori_store_BatchLmdb_get(e,o,id,key);(*e)->DeleteLocalRef(e,key);if((*e)->ExceptionCheck(e))return NULL;if(value){(*e)->SetObjectArrayElement(e,result,i,value);(*e)->DeleteLocalRef(e,value);}}return result;}
JNIEXPORT jobjectArray JNICALL Java_com_hewei_hukori_store_BatchLmdb_scan(JNIEnv*e,jobject o,jlong id,jbyteArray p,jbyteArray a,jint limit){if(limit<1||limit>10000){checked(e,-1);return NULL;}jbyte*pb=(*e)->GetByteArrayElements(e,p,0);if(!pb)return NULL;jbyte*ab=(*e)->GetByteArrayElements(e,a,0);if(!ab){(*e)->ReleaseByteArrayElements(e,p,pb,JNI_ABORT);return NULL;}jclass cls=(*e)->FindClass(e,"[B");struct output s={.e=e,.rows=(*e)->NewObjectArray(e,limit*2,cls,NULL)};int64_t r=s.rows?h_fast_scan(id,(uint8_t*)pb,(*e)->GetArrayLength(e,p),(uint8_t*)ab,(*e)->GetArrayLength(e,a),limit,fast_row,&s):-1;(*e)->ReleaseByteArrayElements(e,p,pb,JNI_ABORT);(*e)->ReleaseByteArrayElements(e,a,ab,JNI_ABORT);return checked(e,r)?s.rows:NULL;}
extern int64_t h_fast_open(const char*);
JNIEXPORT jlong JNICALL Java_com_hewei_hukori_store_BatchLmdb_open(JNIEnv*e,jobject o,jstring path){const char*p=(*e)->GetStringUTFChars(e,path,0);if(!p)return 0;int64_t rc=h_fast_open(p);(*e)->ReleaseStringUTFChars(e,path,p);return checked(e,rc)?rc:0;}
