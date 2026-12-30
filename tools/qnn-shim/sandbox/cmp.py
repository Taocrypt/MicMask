import sys,numpy as np
a=np.fromfile(sys.argv[1],np.float32); b=np.fromfile(sys.argv[2],np.float32)
e=a-b; print('SNR %.2f dB  maxabs %.3g  meanabs %.3g'%(10*np.log10((b**2).sum()/max((e**2).sum(),1e-30)),np.abs(e).max(),np.abs(e).mean()))
